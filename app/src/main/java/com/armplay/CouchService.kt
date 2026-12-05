package com.armplay

import org.json.JSONObject

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The party. Runs in the background for as long as the party lasts (so it carries on from game to game): makes the private
 * hotspot, captures the screen and the game's sound once, encodes ONE H.264 stream and fans it out to every guest, and
 * turns each guest's controller packets into a virtual gamepad on this phone (Player 2..8).
 */
class CouchService : Service(), MiniWeb.Owner {
    companion object {
        const val ACT_STOP = "com.armplay.couch.stop"
        const val NOTE_ID = 7311
        @Volatile var instance: CouchService? = null
        /** messages between the party and ArmPlay's emulator (in its own process) */
        const val G_ON = 1; const val G_OFF = 2; const val G_SURFACE = 3; const val G_NONE = 4; const val G_STATS = 5; const val G_NETPLAY = 6; const val G_NETREPLY = 7
        fun stop(ctx: Context) { ctx.startService(Intent(ctx, CouchService::class.java).setAction(ACT_STOP)) }
    }

    private class Guest(val key: String, val slot: Int, val addr: InetAddress?, @Volatile var port: Int, val ws: MiniWeb.WsClient?, val name: String) {
        @Volatile var seen = System.currentTimeMillis()
        val pad = PadState()
    }

    private val main = Handler(Looper.getMainLooper())
    private var proj: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var enc: MediaCodec? = null
    private var rec: AudioRecord? = null
    private var sock: DatagramSocket? = null
    private var hotspot: WifiManager.LocalOnlyHotspotReservation? = null
    private var webHttp: MiniWeb? = null
    private var webHttps: MiniWeb? = null
    @Volatile private var alive = false
    @Volatile private var csd: ByteArray? = null
    @Volatile private var lastKeyReq = 0L
    private val guests = ConcurrentHashMap<String, Guest>()
    private val slotUsed = BooleanArray(Couch.MAX_GUESTS)
    private var vw = 0; private var vh = 0
    @Volatile private var refresh = false          // the stream heals itself after a loss (guests then don't wait for a complete picture)

    // ---------------- ArmPlay's own emulator: the game's own picture ----------------
    // While a game plays in ArmPlay's emulator, it hands its frames straight to the party (over a Binder, from its own process):
    // guests see only the game, at the game's shape, never ArmPlay's menus, notifications or anything else on this phone.
    // When the game ends (or its process goes), the party goes back to sharing the screen.
    @Volatile private var gameMode = false
    private val gameThread = android.os.HandlerThread("couch-game").also { it.start() }
    private val gameIn by lazy { android.os.Messenger(Handler(gameThread.looper) { m -> onGame(android.os.Message.obtain(m)); true }) }
    override fun onBind(i: Intent?): IBinder? = gameIn.binder
    private fun onGame(m: android.os.Message) {
        val to = m.replyTo
        when (m.what) {
            G_ON -> {
                if (!alive || to == null) return
                if (Couch.padsOnly || !Couch.shareScreen) { reply(to, G_NONE); return }
                if (vd == null) { Handler(gameThread.looper).postDelayed({ onGame(m) }, 500); return }          // the party is still starting
                val (w, h) = gameSource(m.arg1, m.arg2) ?: run { reply(to, G_NONE); return }
                try { to.binder.linkToDeath({ gameOff() }, 0) } catch (_: Exception) { gameOff(); return }
                val s = gameSurface ?: return
                to.send(android.os.Message.obtain(null, G_SURFACE, w, h).apply { data = Bundle().apply { putParcelable("s", s) } })
            }
            G_OFF -> gameOff()
            G_NETPLAY -> {          // NetPlay: invite every phone guest to run this game themselves (they answer if they have it)
                gameOut = to
                val d = m.data ?: return
                val bo = java.io.ByteArrayOutputStream(); val o = java.io.DataOutputStream(bo)
                o.writeByte(Couch.T_NETINVITE); o.writeUTF(d.getString("sys") ?: ""); o.writeUTF(d.getString("core") ?: ""); o.writeUTF(d.getString("name") ?: "")
                o.writeLong(d.getLong("size")); o.writeLong(d.getLong("crc"))
                o.writeUTF(d.getString("file") ?: ""); o.writeBoolean(d.getBoolean("share")); o.flush()          // (Free to share games can be sent)
                val p = bo.toByteArray()
                val s = sock; if (s != null) for (g in guests.values) if (g.addr != null) try { s.send(DatagramPacket(p, p.size, g.addr, g.port)) } catch (_: Exception) {}
                CrashLog.note(this, "Host: NetPlay invite for ${d.getString("name")} sent to ${guests.values.count { it.addr != null }} phone(s)")
            }
            G_STATS -> {          // the game's own count of what it sent last second: passed on to guests' frame counters
                val p = byteArrayOf(Couch.T_HSTATS.toByte(), m.arg1.coerceIn(0, 255).toByte(), (m.arg2 and 0xFFFF).coerceIn(0, 255).toByte(), (m.arg2 ushr 16).coerceIn(0, 255).toByte())
                val s = sock; if (s != null) for (g in guests.values) if (g.addr != null) try { s.send(DatagramPacket(p, p.size, g.addr, g.port)) } catch (_: Exception) {}
            }
        }
    }
    @Volatile private var gameOut: android.os.Messenger? = null
    private fun reply(to: android.os.Messenger, what: Int) { try { to.send(android.os.Message.obtain(null, what)) } catch (_: Exception) { } }
    @Volatile private var gameSurface: android.view.Surface? = null
    /** a new encoder the game's shape (gw x gh: its view), as many lines as the party sends; the screen share stops feeding it */
    @Synchronized private fun gameSource(gw: Int, gh: Int): Pair<Int, Int>? {
        if (gw <= 0 || gh <= 0) return null
        val sc = minOf(1f, minOf(Couch.lines(), 720) / minOf(gw, gh).toFloat())          // (old consoles are 240 lines tall: 720 is three times that, and far less to send)
        val w = ((gw * sc).toInt() / 16 * 16).coerceAtLeast(160); val h = ((gh * sc).toInt() / 16 * 16).coerceAtLeast(160)
        val old = enc
        return try {
            val (e, surf) = newEncoder(w, h)
            vd?.setSurface(null)
            gameMode = true; gameSurface = surf
            vw = w; vh = h; Couch.info.w = w; Couch.info.h = h; csd = null; enc = e
            thread(name = "couch-enc") { pump(e) }
            try { old?.stop(); old?.release() } catch (_: Exception) {}
            for (g in guests.values) welcome(g)
            CrashLog.note(this, "Host: sending the game’s own picture (${w}×$h)")
            Pair(w, h)
        } catch (e: Exception) { CrashLog.note(this, "Host: couldn’t send the game’s picture: ${e.message}"); null }
    }
    @Synchronized private fun gameOff() {
        if (!gameMode) return
        gameMode = false; gameSurface = null
        if (!alive) return
        vw = -1; reshape()          // back to the screen
        CrashLog.note(this, "Host: back to sharing the screen")
    }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        if (i?.action == ACT_STOP) { stopSelf(); return START_NOT_STICKY }
        if (alive || i == null) return START_NOT_STICKY
        startForeground(NOTE_ID, note(), if (Couch.padsOnly) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        alive = true; instance = this
        val code = i.getIntExtra("code", 0)
        @Suppress("DEPRECATION") val data: Intent? = i.getParcelableExtra("data")
        thread(name = "couch-start") { begin(code, data) }
        // Minecraft: is a world open on this phone? (asked every few seconds; guests are told so they can join it in one tap)
        thread(name = "couch-mc") {
            while (alive) {
                val m = Party.probeMinecraft()
                if (if (m == null) Party.mc != null else !m.same(Party.mc)) { Party.mc = m; pushMc(); Party.onChange?.invoke() }
                try { Thread.sleep(3000) } catch (_: Exception) { }
            }
        }
        return START_NOT_STICKY
    }

    private fun status(s: String) { Couch.info.status = s; try { getSystemService(NotificationManager::class.java).notify(NOTE_ID, note()) } catch (_: Exception) {} }

    private fun note(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("couch", "Party", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        val stop = PendingIntent.getService(this, 0, Intent(this, CouchService::class.java).setAction(ACT_STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 1, Intent(this, CouchLobbyActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = guests.size
        return Notification.Builder(this, "couch").setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(if (n == 0) "Party is open" else "Party: ${n + 1} players")
            .setContentText(Couch.info.status).setOngoing(true).setContentIntent(open)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), "End party", stop).build())
            .build()
    }

    // ---------------- start-up ----------------
    private fun begin(code: Int, data: Intent?) {
        val info = Couch.info
        try {
            info.guests.clear(); info.running = false; info.ssid = null; info.pass = null; info.audio = ""
            info.token = ByteArray(4).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
            CrashLog.note(this, "Host: party starting")
            CouchPads.prime(); try { Thread.sleep(600) } catch (_: Exception) {}
            CrashLog.note(this, "Host: controllers before the network: ${CouchPads.status}")
            status("Making the private network…"); network()
            CrashLog.note(this, "Host: controllers after the network: ${CouchPads.status} (helper ${Adb.state})")
            if (Couch.padsOnly) { vw = 0; vh = 0; Couch.info.w = 0; Couch.info.h = 0 }          // TV mode: controllers only, no picture
            else { status("Starting the screen share…"); capture(code, data) }
            sock = DatagramSocket(Couch.UDP_PORT).also { it.sendBufferSize = 4 shl 20 }
            thread(name = "couch-udp") { udpLoop() }
            webHttp = MiniWeb(Couch.HTTP_PORT, this, false, this).also { it.start() }
            try { webHttps = MiniWeb(Couch.HTTPS_PORT, this, true, this).also { it.start() }; CrashLog.note(this, "Host: secure page ready on port ${Couch.HTTPS_PORT}") }
            catch (e: Throwable) { webHttps = null; CrashLog.note(this, "Host: secure page (watch in a browser) couldn't start: ${e.javaClass.simpleName}: ${e.message}") }
            if (!Couch.padsOnly) audio()
            info.running = true
            status("Party is open. Share the code")
            var n = 0
            while (alive) {
                Thread.sleep(1000); prune()
                if (Couch.padsOnly) { if (++n % 2 == 0) for (g in guests.values) if (g.ws == null) welcome(g) }          // no picture to keep guests' connection alive: say hello now and then
                else reshape()
            }
        } catch (e: Throwable) {
            info.running = false
            CrashLog.note(this, "Host: couldn’t start: ${e.message}")
            status("Couldn’t start: " + (e.message ?: e.javaClass.simpleName))
            main.post { stopSelf() }
        }
    }

    private fun network() {
        val info = Couch.info
        if (Couch.netMode == 0) {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            val latch = CountDownLatch(1); val box = arrayOfNulls<WifiManager.LocalOnlyHotspotReservation>(1); var fail = -1
            try {
                wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(r: WifiManager.LocalOnlyHotspotReservation) { box[0] = r; latch.countDown() }
                    override fun onFailed(reason: Int) { fail = reason; latch.countDown() }
                }, main)
            } catch (e: SecurityException) { throw IllegalStateException("ArmPlay needs the Nearby devices permission (or Location on older phones)") }
            if (!latch.await(25, TimeUnit.SECONDS) || box[0] == null) throw IllegalStateException(when (fail) {
                3 -> "Your phone’s own hotspot is on. Turn it off, or switch the party to “Current Wi-Fi or my hotspot”"
                4 -> "Hotspots are blocked on this phone"
                1 -> "No Wi-Fi channel was free for the hotspot"
                else -> "The private hotspot wouldn’t start. Try “Current Wi-Fi or my hotspot” in Settings > Co-Op" })
            hotspot = box[0]
            @Suppress("DEPRECATION") val c = box[0]!!.softApConfiguration
            @Suppress("DEPRECATION") run { info.ssid = c.ssid; info.pass = c.passphrase }
            Thread.sleep(900)
        }
        info.ip = Couch.hostIp() ?: throw IllegalStateException("Couldn’t find this phone’s address. Connect to Wi-Fi or turn on your hotspot")
    }

    private var dpi = 400
    private fun dims(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION") getSystemService(DisplayManager::class.java).getDisplay(0).getRealMetrics(dm)
        dpi = dm.densityDpi
        val line = Couch.lines(); val sc = minOf(1f, line / minOf(dm.widthPixels, dm.heightPixels).toFloat())
        return Pair(((dm.widthPixels * sc).toInt() / 16 * 16).coerceAtLeast(160), ((dm.heightPixels * sc).toInt() / 16 * 16).coerceAtLeast(160))
    }
    private fun newEncoder(w: Int, h: Int): Pair<MediaCodec, android.view.Surface> {
        val kb = Couch.kbpsFor(guests.size.coerceAtLeast(1)); Couch.info.kbps = kb
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, kb * 1000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 60)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)   // no B-frames, any decoder (and browsers) can play it
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_LATENCY, 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_OPERATING_RATE, 60)
        }
        val e = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        // the way game-streaming apps (Moonlight) avoid hiccups: no big complete picture every 2 seconds (a burst Wi-Fi often loses part of,
        // freezing the picture until the next one). Instead a strip of the picture is refreshed every frame, all of it every half second,
        // so a lost packet just smudges a corner for a moment and heals by itself. Only on encoders that can (most phones' can)
        refresh = try { e.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_IntraRefresh) } catch (_: Exception) { false }
        if (refresh) { f.setInteger(MediaFormat.KEY_INTRA_REFRESH_PERIOD, 30); f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 30) }
        try { e.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) }
        catch (x: Exception) {
            f.removeKey(MediaFormat.KEY_PROFILE); f.removeKey(MediaFormat.KEY_LATENCY); f.removeKey(MediaFormat.KEY_OPERATING_RATE)
            if (refresh) { refresh = false; f.removeKey(MediaFormat.KEY_INTRA_REFRESH_PERIOD); f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2) }
            e.reset(); e.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) }
        val surf = e.createInputSurface(); e.start()
        return Pair(e, surf)
    }

    private fun capture(code: Int, data: Intent?) {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = mpm.getMediaProjection(code, data ?: throw IllegalStateException("Screen sharing wasn\u2019t allowed"))
        proj = p
        p.registerCallback(object : MediaProjection.Callback() { override fun onStop() { CrashLog.note(this@CouchService, "Host: Android stopped the screen share (screen off, or sharing was ended)"); main.post { stopSelf() } } }, main)
        val (w, h) = dims(); vw = w; vh = h
        Couch.info.w = vw; Couch.info.h = vh
        val (e, surf) = newEncoder(vw, vh); enc = e
        vd = p.createVirtualDisplay(Couch.VD_NAME, vw, vh, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surf, null, null)
        thread(name = "couch-enc") { pump(e) }
    }

    /** the phone was turned (or the game switched orientation): the picture changes shape, so guests must too */
    @Synchronized private fun reshape() {
        if (gameMode) return          // the game is sending its own picture
        val (w, h) = dims()
        if (w == vw && h == vh) return
        val old = enc
        try {
            val (e, surf) = newEncoder(w, h)
            vd?.resize(w, h, dpi); vd?.setSurface(surf)
            vw = w; vh = h; Couch.info.w = w; Couch.info.h = h; csd = null; enc = e
            thread(name = "couch-enc") { pump(e) }
            try { old?.stop(); old?.release() } catch (_: Exception) {}
            for (g in guests.values) welcome(g)
        } catch (e: Exception) { /* keep the old picture */ }
    }
    private fun welcome(g: Guest) {
        if (g.ws != null) { g.ws.text("{\"w\":$vw,\"h\":$vh,\"slot\":${g.slot},\"pads\":${padsWork()},\"players\":${guests.size + 1}}"); g.ws.needKey = true; return }
        val a = g.addr ?: return
        val w = ByteArray(9)
        w[0] = Couch.T_WELCOME.toByte(); w[1] = g.slot.toByte(); w[2] = (vw shr 8).toByte(); w[3] = vw.toByte(); w[4] = (vh shr 8).toByte(); w[5] = vh.toByte()
        w[6] = if (padsWork()) 1 else 0; w[7] = (guests.size + 1).toByte(); w[8] = ((if (refresh) 1 else 0) or (if (gameMode) 2 else 0)).toByte()
        try { sock?.send(DatagramPacket(w, w.size, a, g.port)) } catch (e: Exception) { CrashLog.note(this, "Host: couldn\u2019t answer ${g.name}: ${e.message}") }
        wantKey()
    }

    // ---------------- video ----------------
    private fun pump(e: MediaCodec) {
        val bi = MediaCodec.BufferInfo(); var frame = 0
        while (alive) {
            val ix = try { e.dequeueOutputBuffer(bi, 100_000) } catch (_: Exception) { break }
            if (ix < 0) continue
            try {
                val buf = e.getOutputBuffer(ix)
                if (buf != null && bi.size > 0) {
                    buf.position(bi.offset); buf.limit(bi.offset + bi.size)
                    val raw = ByteArray(bi.size); buf.get(raw)
                    if ((bi.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) csd = raw
                    else {
                        val key = (bi.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                        val c = csd
                        val payload = if (key && c != null && !startsWithParams(raw)) c + raw else raw
                        if (Couch.shareScreen) sendVideo(frame++, key, bi.presentationTimeUs, payload)
                    }
                }
            } finally { try { e.releaseOutputBuffer(ix, false) } catch (_: Exception) {} }
        }
    }
    private fun startsWithParams(b: ByteArray) = b.size > 5 && b[0].toInt() == 0 && b[1].toInt() == 0 && ((b[2].toInt() == 1 && (b[3].toInt() and 31) == 7) || (b[2].toInt() == 0 && b[3].toInt() == 1 && (b[4].toInt() and 31) == 7))

    private fun sendVideo(frame: Int, key: Boolean, pts: Long, d: ByteArray) {
        if (guests.isEmpty()) return
        Couch.info.frames++
        val s = sock
        val n = (d.size + Couch.MTU_DATA - 1) / Couch.MTU_DATA
        // recovery data (like Moonlight): after every FEC_GROUP packets of a picture, one more that is all of them XORed together, so a guest
        // that lost any ONE of them rebuilds it instead of losing the picture. About 17% more data, far fewer dropped frames
        val parity = ByteArray(Couch.MTU_DATA)
        if (s != null) for (i in 0 until n) {
            val off = i * Couch.MTU_DATA; val len = minOf(Couch.MTU_DATA, d.size - off)
            val p = ByteArray(10 + len)
            p[0] = Couch.T_VIDEO.toByte(); p[1] = (frame shr 24).toByte(); p[2] = (frame shr 16).toByte(); p[3] = (frame shr 8).toByte(); p[4] = frame.toByte()
            p[5] = (i shr 8).toByte(); p[6] = i.toByte(); p[7] = (n shr 8).toByte(); p[8] = n.toByte(); p[9] = if (key) 1 else 0
            System.arraycopy(d, off, p, 10, len)
            for (g in guests.values) if (g.addr != null) try { s.send(DatagramPacket(p, p.size, g.addr, g.port)) } catch (_: Exception) {}
            for (k in 0 until len) parity[k] = (parity[k].toInt() xor d[off + k].toInt()).toByte()
            if (i % Couch.FEC_GROUP == Couch.FEC_GROUP - 1 || i == n - 1) {          // the end of a group: its recovery packet
                val grp = i / Couch.FEC_GROUP
                val q = ByteArray(14 + Couch.MTU_DATA)
                q[0] = Couch.T_FEC.toByte(); System.arraycopy(p, 1, q, 1, 4)
                q[5] = (grp shr 8).toByte(); q[6] = grp.toByte(); q[7] = (n shr 8).toByte(); q[8] = n.toByte(); q[9] = if (key) 1 else 0
                q[10] = (d.size shr 24).toByte(); q[11] = (d.size shr 16).toByte(); q[12] = (d.size shr 8).toByte(); q[13] = d.size.toByte()
                System.arraycopy(parity, 0, q, 14, Couch.MTU_DATA); java.util.Arrays.fill(parity, 0)
                for (g in guests.values) if (g.addr != null) try { s.send(DatagramPacket(q, q.size, g.addr, g.port)) } catch (_: Exception) {}
            }
            // a big picture goes out in small bursts instead of all at once: a phone\u2019s Wi-Fi drops packets when flooded, and every drop freezes the picture until the next key frame
            if (n > 24 && i % 6 == 5) java.util.concurrent.locks.LockSupport.parkNanos(250_000L)
        }
        var web: ByteArray? = null
        for (g in guests.values) g.ws?.let { w ->
            if (web == null) {
                web = ByteArray(10 + d.size); web!![0] = 1; web!![1] = if (key) 1 else 0
                for (k in 0 until 8) web!![2 + k] = (pts shr (56 - 8 * k)).toByte()
                System.arraycopy(d, 0, web!!, 10, d.size)
            }
            w.video(web!!, key)
        }
    }
    private fun wantKey() {
        val t = System.currentTimeMillis(); if (t - lastKeyReq < 300) return; lastKeyReq = t
        try { enc?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) } catch (_: Exception) {}
    }
    /** more guests, lower stream (everyone gets the same one) */
    private fun retune() {
        val kb = Couch.kbpsFor(guests.size); Couch.info.kbps = kb
        try { enc?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, kb * 1000) }) } catch (_: Exception) {}
    }

    // ---------------- sound ----------------
    private fun audio() {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { Couch.info.audio = "No sound (microphone permission not given)"; return }
        try {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(proj!!).addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
            val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
            val min = AudioRecord.getMinBufferSize(48000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val r = AudioRecord.Builder().setAudioPlaybackCaptureConfig(cfg).setAudioFormat(fmt).setBufferSizeInBytes(maxOf(min, 16384)).build()
            r.startRecording(); rec = r
            thread(name = "couch-audio") {
                val chunk = ByteArray(960); var seq = 0
                val web = ByteArray(1 + 3840); web[0] = 2; var wn = 0
                while (alive) {
                    var got = 0
                    while (got < 960 && alive) { val n = r.read(chunk, got, 960 - got); if (n <= 0) { Thread.sleep(2); break }; got += n }
                    if (got < 960 || !Couch.shareScreen || guests.isEmpty()) continue
                    val p = ByteArray(3 + 960); p[0] = Couch.T_AUDIO.toByte(); p[1] = (seq shr 8).toByte(); p[2] = seq.toByte(); seq++
                    System.arraycopy(chunk, 0, p, 3, 960)
                    val s = sock
                    for (g in guests.values) if (g.addr != null && s != null) try { s.send(DatagramPacket(p, p.size, g.addr, g.port)) } catch (_: Exception) {}
                    System.arraycopy(chunk, 0, web, 1 + wn * 960, 960); wn++
                    if (wn == 4) { wn = 0; val copy = web.copyOf(); for (g in guests.values) g.ws?.audio(copy) }
                }
            }
            Couch.info.audio = "Sound on (games that block capturing their sound will be silent for guests)"
        } catch (e: Throwable) { Couch.info.audio = "No sound: " + (e.message ?: "this phone won’t share it") }
    }

    // ---------------- guests ----------------
    @Synchronized private fun join(key: String, addr: InetAddress?, port: Int, ws: MiniWeb.WsClient?, name: String): Guest? {
        guests[key]?.let { return it }
        val slot = slotUsed.indexOfFirst { !it }; if (slot < 0) return null
        slotUsed[slot] = true
        // two guests with the same name (two iPhones, say) get numbers: "iPhone", "iPhone 2", "iPhone 3"
        val base = name.take(21).ifEmpty { "Guest" }
        val taken = guests.values.map { it.name }.toSet()
        val unique = if (base !in taken) base else (2..9).map { "$base $it" }.firstOrNull { it !in taken } ?: "$base ${slot + 2}"
        val g = Guest(key, slot, addr, port, ws, unique)
        guests[key] = g
        Couch.info.guests[key] = "Player ${slot + 2}: ${g.name}" + if (ws != null) " (browser)" else ""
        CouchPads.register(slot)
        CrashLog.note(this, "Host: ${g.name} joined as player ${slot + 2}" + if (ws != null) " (browser)" else "")
        retune(); wantKey(); status("${guests.size + 1} players in the party")
        try { HomeButtonService.instance?.quick?.startSampling() } catch (_: Throwable) {}      // the cast fps tag on the game screen
        return g
    }
    /** browsers: the Minecraft world's news (their page shows a "Join in Minecraft" button) */
    private fun pushMc() { val t = JSONObject().put("mc", Party.mc?.json() ?: JSONObject.NULL).toString(); for (g in guests.values) try { g.ws?.text(t) } catch (_: Exception) { } }
    override fun party(key: String, body: String): String = Party.hostReply(key, body)
    @Synchronized private fun leave(key: String) {
        Party.leave(key)
        val g = guests.remove(key) ?: return
        slotUsed[g.slot] = false; Couch.info.guests.remove(key); Couch.info.rx.remove(key)
        CrashLog.note(this, "Host: ${g.name} left (player ${g.slot + 2})")
        padOut(g.slot, PadState())
        retune(); status(if (guests.isEmpty()) "Party is open. Share the code" else "${guests.size + 1} players in the party")
    }
    private fun prune() {
        val now = System.currentTimeMillis()
        for (g in guests.values) if (g.ws == null && now - g.seen > 6000) leave(g.key)
    }
    private fun input(g: Guest, b: ByteArray, o: Int) {
        val n = PadState(); n.read(b, o); g.seen = System.currentTimeMillis()
        if (!n.same(g.pad)) { g.pad.copyFrom(n); padOut(g.slot, n) }
    }
    // ArmPlay's own emulator is playing: guests' controllers go straight into it (no helper, no virtual controller, a little less delay).
    // Any other game: through the helper's virtual controllers, as before
    @Volatile private var gameAt = 0L; @Volatile private var gameOn = false
    private fun builtinGame(): Boolean { val now = System.currentTimeMillis(); if (now - gameAt > 1000) { gameAt = now; gameOn = PlayActivity.alive(this) }; return gameOn }
    private val loop by lazy { DatagramSocket() }
    private fun padOut(slot: Int, p: PadState) {
        if (builtinGame()) {
            val b = ByteArray(8); b[0] = slot.toByte(); p.write(b, 1)
            try { loop.send(DatagramPacket(b, 8, InetAddress.getLoopbackAddress(), PlayActivity.INPUT_PORT)) } catch (_: Exception) { }
        } else CouchPads.report(slot, p)
    }
    private fun padsWork() = CouchPads.available() || builtinGame()

    private fun udpLoop() {
        val s = sock ?: return
        val buf = ByteArray(2048); val p = DatagramPacket(buf, buf.size)
        while (alive) {
            try { p.length = buf.size; s.receive(p) } catch (_: Exception) { if (!alive) break; continue }
            if (p.length < 1) continue
            val key = p.address.hostAddress ?: continue            // one guest per phone, even when it asks from two sockets
            guests[key]?.let { it.port = p.port }
            when (buf[0].toInt()) {
                Couch.T_HELLO -> {
                    if (p.length < 9 || String(buf, 1, 8) != Couch.info.token) continue
                    val g = join(key, p.address, p.port, null, String(buf, 9, p.length - 9))
                    if (g != null) welcome(g)
                    else try { s.send(DatagramPacket(byteArrayOf(Couch.T_BYE.toByte()), 1, p.address, p.port)) } catch (_: Exception) {}
                }
                Couch.T_INPUT -> guests[key]?.let { if (p.length >= 10) input(it, buf, 3) }
                Couch.T_PING -> guests[key]?.seen = System.currentTimeMillis()
                Couch.T_STATS -> if (p.length >= 2) guests[key]?.let { it.seen = System.currentTimeMillis(); Couch.info.rx[key] = buf[1].toInt() and 255 }
                Couch.T_KEYREQ -> if (guests.containsKey(key)) wantKey()
                Couch.T_NETREPLY -> guests[key]?.let { g -> if (p.length >= 2) try {
                    gameOut?.send(android.os.Message.obtain(null, G_NETREPLY, buf[1].toInt(), 0).apply { data = Bundle().apply { putString("who", g.name) } }) } catch (_: Exception) { } }
                Couch.T_BYE -> leave(key)
            }
        }
    }

    // ---------------- browsers ----------------
    override fun token() = Couch.info.token
    override fun wsOpen(c: MiniWeb.WsClient): Boolean {
        val key = "web:${c.sock.inetAddress?.hostAddress}:${c.sock.port}"
        val g = join(key, null, 0, c, c.device) ?: return false
        c.slot = g.slot
        c.text("{\"w\":$vw,\"h\":$vh,\"slot\":${g.slot},\"pads\":${padsWork()},\"players\":${guests.size + 1}}")
        Party.mc?.let { c.text(JSONObject().put("mc", it.json()).toString()) }
        return true
    }
    override fun wsMessage(c: MiniWeb.WsClient, text: String?, data: ByteArray?) {
        val g = guests.values.firstOrNull { it.ws === c } ?: return
        if (data != null && data.size >= 7) input(g, data, 0)
        else if (text == "k") { c.needKey = true; wantKey() }
        g.seen = System.currentTimeMillis()
    }
    override fun wsClose(c: MiniWeb.WsClient) { guests.values.firstOrNull { it.ws === c }?.let { leave(it.key) } }

    // ---------------- shut-down ----------------
    override fun onDestroy() {
        CrashLog.note(this, "Host: party ended")
        alive = false
        val bye = byteArrayOf(Couch.T_BYE.toByte())
        for (g in guests.values) { g.ws?.close(); if (g.addr != null) try { sock?.send(DatagramPacket(bye, 1, g.addr, g.port)) } catch (_: Exception) {} }
        guests.clear(); Couch.info.guests.clear(); Couch.info.rx.clear(); Party.clear()
        try { webHttp?.stop() } catch (_: Exception) {}
        try { webHttps?.stop() } catch (_: Exception) {}
        try { sock?.close() } catch (_: Exception) {}
        try { rec?.stop(); rec?.release() } catch (_: Exception) {}
        try { vd?.release() } catch (_: Exception) {}
        try { enc?.stop(); enc?.release() } catch (_: Exception) {}
        try { gameThread.quitSafely() } catch (_: Exception) {}
        try { proj?.stop() } catch (_: Exception) {}
        try { hotspot?.close() } catch (_: Exception) {}
        CouchPads.close()
        if (Couch.info.running) Couch.info.status = "Party ended"; Couch.info.running = false; instance = null
        super.onDestroy()
    }
}
