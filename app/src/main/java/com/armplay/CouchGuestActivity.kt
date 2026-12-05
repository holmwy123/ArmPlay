package com.armplay

import android.net.Uri

import android.content.Intent

import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.view.Gravity
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

private class Btn(val label: String, val bit: Int, var cx: Float, var cy: Float, var r: Float)

/**
 * Joining a party from another ArmPlay: the host's screen and sound play full-screen here, and this phone's touch controls
 * (or a controller plugged into it) become Player 2..8 on the host. Opens from the QR code / NFC tap / pasted link.
 */
class CouchGuestActivity : Activity() {
    private lateinit var tv: TextureView
    private lateinit var pad: PadView
    private lateinit var msg: TextView
    private var host = ""; private var token = ""
    @Volatile private var alive = true
    @Volatile private var welcomed = false
    @Volatile private var strayLogged = false
    @Volatile private var surface: Surface? = null
    private var sock: DatagramSocket? = null
    private var addr: InetAddress? = null
    private var dec: MediaCodec? = null
    private var vw = 0; private var vh = 0
    @Volatile private var padsOk = true
    private var crop = 0                                           // 0 whole screen, 1 your half (stacked, top / bottom), 2 your half (side by side), 3 your corner (3-4 player split)
    @Volatile private var mySlot = 0                               // 0 = Player 2 (the host is Player 1)
    private val touch = PadState(); private val phys = PadState()
    @Volatile private var lastRx = 0L
    private val audioQ = ArrayBlockingQueue<ByteArray>(40)

    // video reassembly
    private class Fr(val count: Int, val key: Boolean) {
        val parts = arrayOfNulls<ByteArray>(count); var got = 0
        val fec = arrayOfNulls<ByteArray>((count + Couch.FEC_GROUP - 1) / Couch.FEC_GROUP); var total = -1
    }
    private val frs = HashMap<Int, Fr>(); private var lastShown = -1; private var needKey = true; private var lastKeyReq = 0L
    @Volatile private var healing = false          // the host's stream heals itself after a loss (no waiting for a whole new picture)

    // Bluetooth pad (when the host can't make controllers itself)
    private var hid: BluetoothHidDevice? = null
    @Volatile private var btHost: BluetoothDevice? = null

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        CrashLog.install(this)
        // the screen at 60 Hz while watching (the games are 60): on a 90 / 120 Hz screen a 60 fps picture can't be held for an even number
        // of refreshes every time, so some pictures stayed up longer than others, a slight judder. At 60 each picture gets exactly one refresh
        try {
            val d = display; val cur = d?.mode
            if (d != null && cur != null) d.supportedModes.filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight && it.refreshRate in 55f..65f }
                .minByOrNull { kotlin.math.abs(it.refreshRate - 60f) }?.let { m -> window.attributes = window.attributes.apply { preferredDisplayModeId = m.modeId } }
        } catch (_: Throwable) { }
        try { setup() } catch (e: Throwable) {                      // show what went wrong instead of closing
            CrashLog.record(this, e)
            setContentView(TextView(this).apply { setTextColor(Color.WHITE); setBackgroundColor(Color.BLACK); textSize = 13f; setPadding(48, 48, 48, 48)
                text = "Couldn\u2019t open the party screen.\n\n" + CrashLog.summary(e) })
        }
    }
    private fun setup() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val u = intent?.data
        if (u == null) { finish(); return }
        host = u.getQueryParameter("h") ?: u.host ?: ""
        token = u.getQueryParameter("session") ?: u.getQueryParameter("t") ?: ""
        if (host.isEmpty() || token.length != 8) { finish(); return }
        tv = TextureView(this)
        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { surface = Surface(st); fit() }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) { fit() }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { surface = null; return true }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        pad = PadView(this)
        msg = TextView(this).apply { setTextColor(Color.WHITE); textSize = 16f; setPadding(40, 40, 40, 40); text = "Joining the party…"; setShadowLayer(6f, 0f, 0f, Color.BLACK) }
        val root = FrameLayout(this); root.setBackgroundColor(Color.BLACK)
        fpsView = TextView(this).apply { setTextColor(0xCCFFFFFF.toInt()); textSize = 11f; setShadowLayer(4f, 0f, 0f, Color.BLACK); visibility = View.GONE; setPadding(24, 12, 24, 12) }
        root.addView(tv, FrameLayout.LayoutParams(-1, -1)); root.addView(mask, FrameLayout.LayoutParams(-1, -1)); root.addView(pad, FrameLayout.LayoutParams(-1, -1)); root.addView(msg)
        root.addView(fpsView, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = 40 })
        fpsView.postDelayed(fpsTick, 1000)
        tv.postDelayed(barsTick, 2000)
        setContentView(root)
        try { window.setDecorFitsSystemWindows(false); window.insetsController?.hide(android.view.WindowInsets.Type.systemBars()) } catch (_: Throwable) {}
        val ssid = u.getQueryParameter("s"); val pw = u.getQueryParameter("p") ?: ""
        if (ssid.isNullOrEmpty()) startAll() else joinWifi(ssid, pw)
    }
    // ---------- the party's news: challenges, and the host's Minecraft world (join it in one tap) ----------
    private var mcBtn: android.widget.Button? = null
    @Volatile private var mcShown: String? = null; @Volatile private var mcSkipped: String? = null
    private fun partySync() {
        while (alive) {
            if (welcomed) {
                val r = Party.guestSync(host, token, partyNet)
                val m = Party.Mc.of(r?.optJSONObject("mc"))
                val tag = m?.let { it.world + "|" + it.port }
                if (tag != mcShown && host != "127.0.0.1") { mcShown = tag; runOnUiThread { showMc(m) } }
            }
            try { Thread.sleep(4000) } catch (_: Exception) { }
        }
    }
    private fun joinMc(m: Party.Mc) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Party.mcLink(host, m))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (_: Exception) {
            say("Minecraft isn\u2019t on this phone")
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.mojang.minecraftpe"))) } catch (_: Exception) { }
        }
    }
    private fun showMc(m: Party.Mc?) {
        val root = tv.parent as? FrameLayout ?: return
        mcBtn?.let { root.removeView(it) }; mcBtn = null
        if (m == null) return
        val tag = m.world + "|" + m.port
        val who = m.host.ifEmpty { "The host" }
        val b = android.widget.Button(this).apply {
            isAllCaps = false; textSize = 15f; setTextColor(Color.WHITE); setPadding(48, 28, 48, 28)
            background = android.graphics.drawable.GradientDrawable().apply { setColor(0xF03D7BFF.toInt()); cornerRadius = 60f }
            setOnClickListener { mcSkipped = tag; joinMc(m) }
        }
        root.addView(b, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = 90 })
        mcBtn = b
        // joining straight away (the whole point of tapping in): a short countdown you can stop by tapping "Not now" below it
        if (mcSkipped == tag) { b.text = "Join $who\u2019s world \u201C${m.world}\u201D in Minecraft"; return }
        var left = 4
        val tick = object : Runnable { override fun run() {
            if (mcBtn !== b) return
            if (mcSkipped == tag) { b.text = "Join $who\u2019s world \u201C${m.world}\u201D in Minecraft"; return }
            if (left <= 0) { mcSkipped = tag; b.text = "Join $who\u2019s world \u201C${m.world}\u201D in Minecraft"; joinMc(m); return }
            b.text = "Joining $who\u2019s world \u201C${m.world}\u201D in Minecraft in $left\u2026  (long-press: not now)"; left--; b.postDelayed(this, 1000)
        } }
        b.setOnLongClickListener { mcSkipped = tag; b.text = "Join $who\u2019s world \u201C${m.world}\u201D in Minecraft"; true }
        tick.run()
    }
    private fun startAll() {
        thread(name = "couch-party") { partySync() }
        thread(name = "couch-net") { net() }
        thread(name = "couch-in") { sender() }
        thread(name = "couch-snd") { sound() }
    }
    private var netCb: android.net.ConnectivityManager.NetworkCallback? = null
    @Volatile private var partyNet: android.net.Network? = null
    /** joins the party's Wi-Fi from inside ArmPlay (Android asks once: Connect), so no separate Wi-Fi code is needed */
    private fun joinWifi(ssid: String, pw: String) {
        say("Joining the party Wi-Fi\u2026 tap Connect when Android asks")
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        try {
            val spec = android.net.wifi.WifiNetworkSpecifier.Builder().setSsid(ssid).apply { if (pw.length >= 8) setWpa2Passphrase(pw) }.build()
            val req = android.net.NetworkRequest.Builder().addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(spec).build()
            val cb = object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(n: android.net.Network) { partyNet = n; say("Joining the party\u2026"); startAll() }
                override fun onUnavailable() { say("Couldn\u2019t join the party Wi-Fi") }
            }
            netCb = cb
            cm.requestNetwork(req, cb, 30000)
        } catch (e: Throwable) { say("Couldn\u2019t join the party Wi-Fi (${e.javaClass.simpleName}: ${e.message}). Join it in Wi-Fi settings, then paste the link") }
    }

    // how well the cast is doing: pictures shown per second, and pictures lost on the way
    @Volatile private var shownFrames = 0; @Volatile private var lostFrames = 0
    private lateinit var fpsView: TextView
    private val fpsTick = object : Runnable {
        private var last = 0; private var lastLost = 0; private var lastFixed = 0
        override fun run() {
            val n = shownFrames; val l = lostFrames; val fx = rebuilt
            if (welcomed) { fpsView.text = "${n - last} fps" + (if (l - lastLost > 0) "  \u00B7  ${l - lastLost} lost" else "") + (if (fx - lastFixed > 0) "  \u00B7  ${fx - lastFixed} fixed" else "") +
                (if (System.currentTimeMillis() - hostAt < 2500) "\nhost: $hostSent sent, $hostNew new" + (if (hostSkip > 0) ", $hostSkip missed" else "") else ""); fpsView.visibility = View.VISIBLE }
            lastFixed = fx
            if (welcomed) { val m = byteArrayOf(Couch.T_STATS.toByte(), (n - last).coerceIn(0, 255).toByte()); Thread { send(m) }.start() }      // tell the host what actually arrived
            last = n; lastLost = l
            fpsView.postDelayed(this, 1000)
        }
    }
    private fun say(s: String?) = runOnUiThread { if (s == null) msg.visibility = View.GONE else { msg.text = s; msg.visibility = View.VISIBLE } }

    // ---------- network ----------
    private val socks = ArrayList<DatagramSocket>()
    /** two sockets try at once: one tied to the party Wi-Fi Android just connected us to, and one on the phone\u2019s normal route.
     *  Whichever hears the host first is the one used (phones differ in which of them can reach a private hotspot). */
    private fun net() {
        try {
            addr = InetAddress.getByName(host)
            partyNet?.let { n -> try { val x = DatagramSocket(); n.bindSocket(x); socks.add(x) } catch (e: Exception) { CrashLog.note(this, "Guest: couldn\u2019t tie a socket to the party Wi-Fi: ${e.message}") } }
            socks.add(DatagramSocket())
            for (x in socks) { x.soTimeout = 400; x.receiveBufferSize = 1 shl 20 }
            sock = socks[0]; lastRx = System.currentTimeMillis()
            CrashLog.note(this, "Guest: looking for the host at $host (${socks.size} ways to reach it)")
            for (i in 1 until socks.size) { val x = socks[i]; thread(name = "couch-net$i") { listen(x, false) } }
            listen(socks[0], true)
        } catch (e: Exception) { say("Couldn\u2019t connect: ${e.message}") }
    }
    private fun listen(s: DatagramSocket, main: Boolean) {
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY) } catch (_: Exception) {}      // the network thread is never kept waiting
        val buf = ByteArray(2048); val p = DatagramPacket(buf, buf.size)
        var lastHello = 0L
        while (alive) {
            if (main) {
                val now = System.currentTimeMillis()
                if (!welcomed && now - lastHello > 400) { lastHello = now; hello() }
            }
            try { p.length = buf.size; s.receive(p) } catch (_: SocketTimeoutException) {
                if (main) {
                    if (welcomed && System.currentTimeMillis() - lastRx > 6000) say("Lost the host. Are you still on the party\u2019s Wi-Fi?")
                    else if (!welcomed && System.currentTimeMillis() - lastRx > 15000) { CrashLog.note(this, "Guest: no answer from the host at $host"); say("Can\u2019t reach the host at $host. Is the party still open on the host\u2019s phone?") }
                }
                continue
            } catch (_: Exception) { if (!alive) break; continue }
            if (p.length < 1) continue
            // the host may answer from a different address of its own than the one we dialled (phones with several networks), so match on the port, not the address
            if (p.address != addr) { if (!strayLogged) { strayLogged = true; CrashLog.note(this, "Guest: answer came from ${p.address.hostAddress} (we dialled $host)") }; if (p.port != Couch.UDP_PORT) continue }
            lastRx = System.currentTimeMillis()
            if (!welcomed && buf[0].toInt() == Couch.T_WELCOME) sock = s              // this way works: use it from now on
            if (s !== sock) continue
            handlePacket(buf, p.length)
        }
    }
    private fun handlePacket(buf: ByteArray, len: Int) {
        when (buf[0].toInt()) {
            Couch.T_WELCOME -> if (len >= 8) {
                val nw = ((buf[2].toInt() and 255) shl 8) or (buf[3].toInt() and 255); val nh = ((buf[4].toInt() and 255) shl 8) or (buf[5].toInt() and 255)
                if (vw != 0 && (nw != vw || nh != vh)) {                 // the host turned its phone: start the picture again at the new shape
                    val old = dec; dec = null; frs.clear(); needKey = true; lastShown = -1
                    try { old?.stop(); old?.release() } catch (_: Exception) {}
                }
                vw = nw; vh = nh; runOnUiThread { fit() }
                padsOk = buf[6].toInt() != 0
                healing = len >= 9 && (buf[8].toInt() and 1) != 0
                // ArmPlay's own game: the picture is already exactly the game, edges and all. Guessing black bars from the picture would cut
                // into dark scenes (Super Mario Bros. underground), so it's switched off
                gamePic = len >= 9 && (buf[8].toInt() and 2) != 0
                if (gamePic && bars != null) { bars = null; runOnUiThread { fit() } }
                mySlot = buf[1].toInt() and 255; runOnUiThread { fit() }
                if (!welcomed && nw == 0) { welcomed = true; CrashLog.note(this, "Guest: connected as player ${(buf[1].toInt() and 255) + 2} (TV mode)"); say(if (padsOk) "You are Player ${(buf[1].toInt() and 255) + 2}. This phone is your controller: watch the TV" else "Connected, but the host can\u2019t make controllers yet"); runOnUiThread { tv.visibility = View.INVISIBLE; msg.postDelayed({ if (vw == 0) say(null) }, 5000) } }
                if (!welcomed) { welcomed = true; CrashLog.note(this, "Guest: connected as player ${(buf[1].toInt() and 255) + 2}"); say(if (padsOk) "Connected: you are Player ${(buf[1].toInt() and 255) + 2}. Waiting for the picture…" else "Connected, but the host can’t make controllers yet. Tap BT to use Bluetooth as Player 2"); runOnUiThread { fit() } }
            }
            Couch.T_VIDEO -> if (welcomed) video(buf, len)
            Couch.T_FEC -> if (welcomed) recovery(buf, len)
            Couch.T_NETINVITE -> if (welcomed) netInvite(buf.copyOf(len))
            Couch.T_HSTATS -> if (len >= 4) { hostNew = buf[1].toInt() and 255; hostSent = buf[2].toInt() and 255; hostSkip = buf[3].toInt() and 255; hostAt = System.currentTimeMillis() }
            Couch.T_AUDIO -> if (len >= 963) { if (audioQ.remainingCapacity() < 4) audioQ.clear(); audioQ.offer(buf.copyOfRange(3, len)) }
            Couch.T_BYE -> { CrashLog.note(this, "Guest: the host sent party ended / full"); say("The party ended"); alive = false; runOnUiThread { finish() } }
        }

    }
    private fun sendAll(b: ByteArray) { val a = addr ?: return; for (x in socks.toList()) try { x.send(DatagramPacket(b, b.size, a, Couch.UDP_PORT)) } catch (_: Exception) {} }
    private fun send(b: ByteArray) { val s = sock; val a = addr; if (s != null && a != null) try { s.send(DatagramPacket(b, b.size, a, Couch.UDP_PORT)) } catch (_: Exception) {} }
    private fun hello() {
        val name = (PalPass.name.ifEmpty { android.os.Build.MODEL }).toByteArray().take(24).toByteArray()
        val m = byteArrayOf(Couch.T_HELLO.toByte()) + token.toByteArray() + name
        if (welcomed) send(m) else sendAll(m)
    }
    private fun wantKey() { val t = System.currentTimeMillis(); if (t - lastKeyReq > 400) { lastKeyReq = t; send(byteArrayOf(Couch.T_KEYREQ.toByte())) } }

    private fun video(b: ByteArray, len: Int) {
        if (len < 11) return
        val id = ((b[1].toInt() and 255) shl 24) or ((b[2].toInt() and 255) shl 16) or ((b[3].toInt() and 255) shl 8) or (b[4].toInt() and 255)
        val idx = ((b[5].toInt() and 255) shl 8) or (b[6].toInt() and 255); val cnt = ((b[7].toInt() and 255) shl 8) or (b[8].toInt() and 255)
        if (idx >= cnt || cnt > 4000) return
        val f = frs.getOrPut(id) { Fr(cnt, b[9].toInt() != 0) }
        if (f.count != cnt || f.parts[idx] != null) return
        f.parts[idx] = b.copyOfRange(10, len); f.got++
        complete(id, f)
    }
    /** a group's recovery packet: kept, and if exactly one of its packets is missing, that one is rebuilt */
    private fun recovery(b: ByteArray, len: Int) {
        if (len < 14 + Couch.MTU_DATA) return
        val id = ((b[1].toInt() and 255) shl 24) or ((b[2].toInt() and 255) shl 16) or ((b[3].toInt() and 255) shl 8) or (b[4].toInt() and 255)
        val grp = ((b[5].toInt() and 255) shl 8) or (b[6].toInt() and 255); val cnt = ((b[7].toInt() and 255) shl 8) or (b[8].toInt() and 255)
        if (cnt <= 0 || cnt > 4000 || (lastShown >= 0 && id <= lastShown)) return
        val f = frs.getOrPut(id) { Fr(cnt, b[9].toInt() != 0) }
        if (f.count != cnt || grp >= f.fec.size || f.got == f.count) return
        f.total = ((b[10].toInt() and 255) shl 24) or ((b[11].toInt() and 255) shl 16) or ((b[12].toInt() and 255) shl 8) or (b[13].toInt() and 255)
        f.fec[grp] = b.copyOfRange(14, 14 + Couch.MTU_DATA)
        complete(id, f)
    }
    private fun rebuild(f: Fr) {
        if (f.total < 0) return
        for (grp in f.fec.indices) {
            val par = f.fec[grp] ?: continue
            val from = grp * Couch.FEC_GROUP; val to = minOf(f.count, from + Couch.FEC_GROUP)
            var miss = -1; var n = 0
            for (i in from until to) if (f.parts[i] == null) { miss = i; n++ }
            if (n != 1) continue
            val out = par.copyOf()
            for (i in from until to) if (i != miss) { val x = f.parts[i]!!; for (k in x.indices) out[k] = (out[k].toInt() xor x[k].toInt()).toByte() }
            val size = if (miss == f.count - 1) f.total - miss * Couch.MTU_DATA else Couch.MTU_DATA
            if (size <= 0 || size > Couch.MTU_DATA) continue
            f.parts[miss] = out.copyOf(size); f.got++; rebuilt++
        }
    }
    @Volatile private var rebuilt = 0
    // the host's own count (ArmPlay's emulator only): pictures it sent last second, how many were really new, and how many game frames it missed
    @Volatile private var hostNew = 0; @Volatile private var hostSent = 0; @Volatile private var hostSkip = 0; @Volatile private var hostAt = 0L
    private fun complete(id: Int, f: Fr) {
        if (f.got < f.count) rebuild(f)
        if (f.got == f.count) {
            frs.remove(id); frs.keys.removeAll { it < id }
            if (lastShown >= 0 && id != lastShown + 1) {            // something was lost
                val gone = (id - lastShown - 1).coerceIn(1, 60); lostFrames += gone
                // a stream that heals itself: carry on (the smudge clears within half a second); only a long gap asks for a whole picture
                if (!healing || gone > 20) needKey = true
            }
            if (needKey && !f.key) { wantKey(); return }
            if (f.key) needKey = false
            lastShown = id
            var n = 0; for (x in f.parts) n += x!!.size
            val all = ByteArray(n); var o = 0; for (x in f.parts) { System.arraycopy(x!!, 0, all, o, x.size); o += x.size }
            feed(all, f.key)
        } else if (frs.size > 8) { frs.clear(); if (!healing) { needKey = true; wantKey() } }
    }

    private fun feed(d: ByteArray, key: Boolean) {
        var c = dec
        if (c == null) {
            val s = surface ?: return
            if (!key || vw == 0) return
            try {
                val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, vw, vh)
                f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1); f.setInteger(MediaFormat.KEY_PRIORITY, 0); f.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC); c.configure(f, s, null, 0); c.start(); dec = c
                val dd = c
                // pictures shown evenly: Wi-Fi delivers them in clumps (two at once, then a gap), and showing each the moment it's
                // decoded made two land on the same screen refresh (one never seen) and then none on the next: a stutter even at "60 fps".
                // Each is now given its own moment, one game frame after the last, unless they're falling behind (then it catches up at once)
                thread(name = "couch-dec") { val bi = MediaCodec.BufferInfo(); var first = true; var lastShow = 0L
                    val step = 16_600_000L
                    while (alive) { val ix = try { dd.dequeueOutputBuffer(bi, 10_000) } catch (_: Exception) { break }
                        if (ix >= 0) {
                            val now = System.nanoTime()
                            var at = maxOf(now, lastShow + step)
                            if (at - now > 2 * step) at = now          // too far behind: no waiting, catch up
                            lastShow = at
                            try { dd.releaseOutputBuffer(ix, at); shownFrames++ } catch (_: Exception) {}
                            if (first) { first = false; say(null) } } } }
            } catch (e: Exception) { say("This phone couldn’t start the video decoder"); return }
        }
        try {
            val ix = c!!.dequeueInputBuffer(0)
            if (ix < 0) { if (!healing) needKey = true; lostFrames++; return }
            val ib = c.getInputBuffer(ix)!!; ib.clear(); ib.put(d)
            c.queueInputBuffer(ix, 0, d.size, System.nanoTime() / 1000, 0)
        } catch (_: Exception) { needKey = true }
    }

    private fun sound() {
        var at: AudioTrack? = null
        try {
            val min = AudioTrack.getMinBufferSize(48000, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            at = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY).setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(maxOf(min, 7680)).build()
            at.play()
            while (alive) { val d = audioQ.poll(200, TimeUnit.MILLISECONDS) ?: continue; if (!quiet) at.write(d, 0, d.size) }          // (quiet: playing the game ourselves, NetPlay)
        } catch (_: Exception) {} finally { try { at?.stop(); at?.release() } catch (_: Exception) {} }
    }

    // ---------- controls ----------
    private fun merged(): PadState {
        val m = PadState(touch.btn or phys.btn, if (phys.hat != 0) phys.hat else touch.hat)
        for (i in 0 until 4) m.ax[i] = if (abs(phys.ax[i]) > abs(touch.ax[i])) phys.ax[i] else touch.ax[i]
        return m
    }
    private fun sender() {
        var last = PadState(-1); var seq = 0; var lastT = 0L
        while (alive) {
            try { Thread.sleep(8) } catch (_: Exception) {}
            if (!welcomed) continue
            val m = merged(); val now = System.currentTimeMillis()
            if (m.same(last) && now - lastT < 100) continue
            last = m; lastT = now
            val bt = btHost
            if (bt != null) { try { hid?.sendReport(bt, 0, m.bytes()) } catch (_: Exception) {} }
            else { val p = ByteArray(10); p[0] = Couch.T_INPUT.toByte(); seq++; p[1] = (seq shr 8).toByte(); p[2] = seq.toByte(); m.write(p, 3); send(p) }
        }
    }

    private val keyMap = mapOf(KeyEvent.KEYCODE_BUTTON_A to PadState.A, KeyEvent.KEYCODE_BUTTON_B to PadState.B, KeyEvent.KEYCODE_BUTTON_X to PadState.X,
        KeyEvent.KEYCODE_BUTTON_Y to PadState.Y, KeyEvent.KEYCODE_BUTTON_L1 to PadState.L1, KeyEvent.KEYCODE_BUTTON_R1 to PadState.R1,
        KeyEvent.KEYCODE_BUTTON_L2 to PadState.L2, KeyEvent.KEYCODE_BUTTON_R2 to PadState.R2, KeyEvent.KEYCODE_BUTTON_SELECT to PadState.SELECT,
        KeyEvent.KEYCODE_BUTTON_START to PadState.START, KeyEvent.KEYCODE_BUTTON_MODE to PadState.MODE, KeyEvent.KEYCODE_BUTTON_THUMBL to PadState.L3,
        KeyEvent.KEYCODE_BUTTON_THUMBR to PadState.R3)
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if ((e.source and InputDevice.SOURCE_GAMEPAD) == 0 && (e.source and InputDevice.SOURCE_DPAD) == 0) return super.dispatchKeyEvent(e)
        val down = e.action == KeyEvent.ACTION_DOWN
        val bit = keyMap[e.keyCode]
        if (bit != null) { phys.btn = if (down) phys.btn or bit else phys.btn and bit.inv(); return true }
        return super.dispatchKeyEvent(e)
    }
    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {
        if ((e.source and InputDevice.SOURCE_JOYSTICK) == 0 || e.action != MotionEvent.ACTION_MOVE) return super.dispatchGenericMotionEvent(e)
        fun ax(a: Int): Int { val v = e.getAxisValue(a); return if (abs(v) < 0.12f) 0 else (v * 127).toInt() }
        phys.ax[0] = ax(MotionEvent.AXIS_X); phys.ax[1] = ax(MotionEvent.AXIS_Y); phys.ax[2] = ax(MotionEvent.AXIS_Z); phys.ax[3] = ax(MotionEvent.AXIS_RZ)
        val hx = e.getAxisValue(MotionEvent.AXIS_HAT_X).toInt(); val hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y).toInt()
        phys.hat = PadState.hat(hx, hy)
        var b = phys.btn and (PadState.L2 or PadState.R2).inv()
        if (e.getAxisValue(MotionEvent.AXIS_LTRIGGER) > 0.5f) b = b or PadState.L2
        if (e.getAxisValue(MotionEvent.AXIS_RTRIGGER) > 0.5f) b = b or PadState.R2
        phys.btn = b
        return true
    }

    // ---------- picture shape ----------
    /** split view: black over everything but your own window */
    private class Mask(ctx: android.content.Context) : View(ctx) {
        var win: android.graphics.RectF? = null
        private val p = android.graphics.Paint().apply { color = Color.BLACK }
        override fun onDraw(c: android.graphics.Canvas) {
            val r = win ?: return; val w = width.toFloat(); val h = height.toFloat()
            c.drawRect(0f, 0f, w, r.top, p); c.drawRect(0f, r.bottom, w, h, p); c.drawRect(0f, r.top, r.left, r.bottom, p); c.drawRect(r.right, r.top, w, r.bottom, p)
        }
    }
    private val mask by lazy { Mask(this) }
    private fun fit() {
        if (!::tv.isInitialized || vw == 0 || tv.width == 0) return
        val tw = tv.width.toFloat(); val th = tv.height.toFloat()
        val s = min(tw / vw, th / vh); val cw = vw * s; val ch = vh * s
        val m = Matrix(); m.setScale(cw / tw, ch / th, tw / 2, th / 2)
        val pi = mySlot + 1                                        // 0 = host, 1 = first guest...
        // the part of the picture that is this player\u2019s own window, as fractions of the whole picture (l, t, r, b)
        // (the host's own picture may have black bars: the windows are measured inside what is left, so a half is centred on its game, bars not counted)
        val base = bars ?: floatArrayOf(0f, 0f, 1f, 1f)
        fun sub(a: FloatArray) = floatArrayOf(base[0] + (base[2] - base[0]) * a[0], base[1] + (base[3] - base[1]) * a[1], base[0] + (base[2] - base[0]) * a[2], base[1] + (base[3] - base[1]) * a[3])
        val rg: FloatArray? = when {
            crop == 1 && pi < 2 -> sub(if (pi == 0) floatArrayOf(0f, 0f, 1f, 0.5f) else floatArrayOf(0f, 0.5f, 1f, 1f))
            crop == 2 && pi < 2 -> sub(if (pi == 0) floatArrayOf(0f, 0f, 0.5f, 1f) else floatArrayOf(0.5f, 0f, 1f, 1f))
            crop == 3 && pi < 4 -> sub(floatArrayOf(if (pi % 2 == 0) 0f else 0.5f, if (pi < 2) 0f else 0.5f, if (pi % 2 == 0) 0.5f else 1f, if (pi < 2) 0.5f else 1f))
            crop == 0 && bars != null && squarish() -> bars                // black bars cut away (squarish screens only)
            else -> null
        }
        if (rg != null) {
            val z = min(tw / (cw * (rg[2] - rg[0])), th / (ch * (rg[3] - rg[1])))                    // zoom until that window fills the screen
            val qx = tw / 2 - cw / 2 + cw * (rg[0] + rg[2]) / 2; val qy = th / 2 - ch / 2 + ch * (rg[1] + rg[3]) / 2   // the window\u2019s centre
            m.postScale(z, z, qx, qy); m.postTranslate(tw / 2 - qx, th / 2 - qy)                      // and put that centre in the middle
            // your window only: everything around it (the other players' views) is blacked out, so it looks like your own screen
            if (crop != 0) {
                val l = tw / 2 - cw / 2 + cw * rg[0]; val t = th / 2 - ch / 2 + ch * rg[1]; val r = tw / 2 - cw / 2 + cw * rg[2]; val b = th / 2 - ch / 2 + ch * rg[3]
                mask.win = android.graphics.RectF((l - qx) * z + tw / 2, (t - qy) * z + th / 2, (r - qx) * z + tw / 2, (b - qy) * z + th / 2)
            } else mask.win = null
        } else mask.win = null
        mask.invalidate()
        tv.setTransform(m)
    }
    // ---------- black bars: on a squarish screen (a foldable) they waste room, so the picture is cropped to what is in them ----------
    @Volatile private var bars: FloatArray? = null            // the part of the picture with something in it (l, t, r, b as fractions), or null = whole picture
    private var barsPend: FloatArray? = null; private var barsVotes = 0
    @Volatile private var gamePic = false
    private val barsTick = object : Runnable { override fun run() { try { if (!gamePic) scanBars() } catch (_: Throwable) {}; tv.postDelayed(this, 700) } }
    private fun squarish(): Boolean { val a = maxOf(tv.width, tv.height).toFloat() / minOf(tv.width, tv.height).coerceAtLeast(1); return a < 1.6f }
    private fun sameBars(a: FloatArray?, b: FloatArray?): Boolean = if (a == null || b == null) a == b else (0..3).all { Math.abs(a[it] - b[it]) < 0.03f }
    private fun scanBars() {
        if (!welcomed || vw == 0 || tv.width == 0 || !tv.isAvailable) return
        val bw = 96; val bh = (96f * vh / vw).toInt().coerceAtLeast(8)
        val bm = tv.getBitmap(bw, bh) ?: return
        val px = IntArray(bw * bh); bm.getPixels(px, 0, bw, 0, 0, bw, bh); bm.recycle()
        // a column (row) is a bar when nearly all of it is black: a few lit pixels (the FPS counter and its little line, a clock) do not count
        val colDark = IntArray(bw); val rowDark = IntArray(bh)
        for (y in 0 until bh) for (x in 0 until bw) {
            val c = px[y * bw + x]; val l = (((c shr 16) and 255) * 3 + ((c shr 8) and 255) * 6 + (c and 255)) / 10
            if (l < 10) { colDark[x]++; rowDark[y]++ }
        }
        fun colBar(x: Int) = colDark[x] >= bh * 0.8f
        fun rowBar(y: Int) = rowDark[y] >= bw * 0.8f
        var l = 0; while (l < bw && colBar(l)) l++
        var r = bw; while (r > l && colBar(r - 1)) r--
        var t = 0; while (t < bh && rowBar(t)) t++
        var b = bh; while (b > t && rowBar(b - 1)) b--
        if (r - l < bw * 0.35f || b - t < bh * 0.35f) return    // an all-dark scene is not bars: keep what it was
        val fl = l.toFloat() / bw; val ft = t.toFloat() / bh; val fr = r.toFloat() / bw; val fb = b.toFloat() / bh
        val res = if (fl > 0.03f || ft > 0.03f || fr < 0.97f || fb < 0.97f) floatArrayOf(fl, ft, fr, fb) else null
        // Real bars stay black however the game looks; a dark scene in a full-screen game does not for long. So: slow to crop (the same
        // answer for about 3.5 seconds), quick to give the picture back (as soon as something lights up where the bar was).
        val cur = bars
        val less = cur != null && (res == null || res[0] < cur[0] - 0.03f || res[1] < cur[1] - 0.03f || res[2] > cur[2] + 0.03f || res[3] > cur[3] + 0.03f)
        if (sameBars(res, barsPend)) barsVotes++ else { barsPend = res; barsVotes = 1 }
        if (barsVotes >= (if (less) 2 else 5) && !sameBars(barsPend, bars)) { bars = barsPend; runOnUiThread { fit() } }
    }

    private fun cycleCrop() {
        crop = (crop + 1) % 4; fit()
        val pi = mySlot + 2
        say(when (crop) {
            0 -> "Whole screen"
            1 -> if (pi <= 2) "Your half (top / bottom split): zoomed to your window" else "Players 1 and 2 only in this split: showing everything"
            2 -> if (pi <= 2) "Your half (side by side split): centred, zoomed to your window" else "Players 1 and 2 only in this split: showing everything"
            else -> if (pi <= 4) "Your quarter (3 to 4 player split): zoomed to your window" else "Only players 1 to 4 have a quarter: showing everything" })
        Handler(Looper.getMainLooper()).postDelayed({ if (welcomed) say(null) }, 2500)
    }

    // ---------- Bluetooth gamepad ----------
    private fun bluetoothPad() {
        val ad = BluetoothAdapter.getDefaultAdapter()
        if (ad == null || !ad.isEnabled) { say("Turn Bluetooth on first, and pair this phone with the host in Bluetooth settings"); return }
        if (checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED) { requestPermissions(arrayOf(android.Manifest.permission.BLUETOOTH_CONNECT), 61); return }
        ad.getProfileProxy(this, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                val h = proxy as BluetoothHidDevice; hid = h
                val sdp = BluetoothHidDeviceAppSdpSettings("ArmPlay Pad", "Gamepad", "ArmPlay", BluetoothHidDevice.SUBCLASS2_GAMEPAD,
                    ByteArray(PadState.DESC.size) { PadState.DESC[it].toByte() })
                h.registerApp(sdp, null, null, { r -> r.run() }, object : BluetoothHidDevice.Callback() {
                    override fun onAppStatusChanged(d: BluetoothDevice?, registered: Boolean) { if (registered) runOnUiThread { chooseHost(h, ad) } }
                    override fun onConnectionStateChanged(d: BluetoothDevice?, state: Int) {
                        if (state == BluetoothProfile.STATE_CONNECTED) { btHost = d; say("Bluetooth pad connected. Your controls now go over Bluetooth") }
                        else if (state == BluetoothProfile.STATE_DISCONNECTED) btHost = null
                    }
                })
            }
            override fun onServiceDisconnected(profile: Int) { hid = null; btHost = null }
        }, BluetoothProfile.HID_DEVICE)
    }
    private fun chooseHost(h: BluetoothHidDevice, ad: BluetoothAdapter) {
        val list = try { ad.bondedDevices.toList() } catch (_: SecurityException) { emptyList() }
        if (list.isEmpty()) { say("Pair this phone with the host in Bluetooth settings first"); return }
        AlertDialog.Builder(this).setTitle("Which phone is the host?")
            .setItems(list.map { try { it.name ?: it.address } catch (_: SecurityException) { it.address } }.toTypedArray()) { _, i -> try { h.connect(list[i]) } catch (_: SecurityException) {} }
            .setNegativeButton("Cancel", null).show()
    }

    // ---------- NetPlay: the host asks us to run the game ourselves (smoother than watching: no video at all) ----------
    @Volatile private var quiet = false          // our own game is in front: the stream's sound is not played
    override fun onStart() { super.onStart(); quiet = false }
    override fun onStop() { super.onStop(); quiet = true }
    @Volatile private var inviting = false
    private fun netInvite(b: ByteArray) {
        if (inviting) return
        val inp = java.io.DataInputStream(java.io.ByteArrayInputStream(b, 1, b.size - 1))
        val sys: String; val core: String; val name: String; val size: Long; val crc: Long
        try { sys = inp.readUTF(); core = inp.readUTF(); name = inp.readUTF(); size = inp.readLong(); crc = inp.readLong() } catch (_: Exception) { return }
        val file = try { inp.readUTF() } catch (_: Exception) { "" }; val share = try { inp.readBoolean() } catch (_: Exception) { false }
        inviting = true
        Thread {
            // the same game, byte for byte (its size, then its fingerprint): a different version would play differently and drift apart
            val all = try { Scanner.scan(this) } catch (_: Throwable) { emptyList<Game>() }
            val mine = all.firstOrNull { g -> g.system == sys && g.path != null && java.io.File(g.path).length() == size && NetPlay.fingerprint(java.io.File(g.path)).second == crc }
            // the same game but a different copy (another region, revision or hack): Link needs the exact same one
            val other = if (mine == null) all.firstOrNull { g -> g.system == sys && PalPass.fingerprint(sys, g.name) == PalPass.fingerprint(sys, name) } else null
            send(byteArrayOf(Couch.T_NETREPLY.toByte(), if (mine != null || share) 1 else 0))
            runOnUiThread {
                if (mine == null && share && file.isNotEmpty() && size in 1..NetPlay.SHARE_MAX) { netGetShared(sys, core, name, file, size, other?.path); return@runOnUiThread }
                if (mine == null && other != null) { inviting = false; say("You have a different copy of $name (${java.io.File(other.path ?: "").name}). Link needs the exact same one as the host, so you\u2019ll keep casting."); fpsView.postDelayed({ say(null) }, 7000); return@runOnUiThread }
                if (mine == null) { inviting = false; say("The host wants to Link up for $name, but you don\u2019t have that game (the exact same version) in ArmPlay. You\u2019ll keep casting."); fpsView.postDelayed({ say(null) }, 6000); return@runOnUiThread }
                android.app.AlertDialog.Builder(this).setTitle("Link up for $name?")
                    .setMessage("You have it too, so it can run on your phone: as smooth as playing it yourself, with only your buttons travelling over the Wi-Fi.\n\nYour own saves for it aren\u2019t touched.")
                    .setPositiveButton("Link") { _, _ ->
                        inviting = false
                        try {
                            startActivity(Intent(this, PlayActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                .putExtra("core", core).putExtra("path", mine.path).putExtra("sys", sys).putExtra("name", name).putExtra("id", mine.id).putExtra("netHost", host).putExtra("netWifi", partyNet?.networkHandle ?: 0L))
                        } catch (e: Exception) { say("Couldn\u2019t open the game (${e.message})") }
                    }
                    .setNegativeButton("Keep casting") { _, _ -> inviting = false }
                    .setCancelable(false).show()
            }
        }.start()
    }

    /** a Free to share game we haven't got: the host sends it (saved in your ROMs folder, like one you'd added yourself) */
    private fun netGetShared(sys: String, core: String, name: String, file: String, size: Long, otherCopy: String?) {
        val folder = Systems.byId(sys)?.folders?.firstOrNull() ?: sys
        val first = java.io.File(java.io.File(Prefs.romDir, folder), file.replace('/', '_'))
        var target = first; var n = 2
        while (target.exists()) { target = java.io.File(first.parentFile, "${first.nameWithoutExtension} ($n).${first.extension}"); n++ }          // (never over a file you have)
        android.app.AlertDialog.Builder(this).setTitle("Get $name and Link up?")
            .setMessage("$name is free to share, so the host can send it to you (${(size + 524287) / 1048576} MB" + (if (size > 200L * 1024 * 1024) ", which can take a few minutes" else "") + "). You both play it on your own phones, and afterwards you can keep it or delete it." +
                (if (otherCopy != null) "\n\nYou already have a different copy (${java.io.File(otherCopy).name}). Link needs the exact same one as the host, so theirs is sent as well: yours isn\u2019t touched." else ""))
            .setPositiveButton("Get it and Link") { _, _ ->
                inviting = false
                try {
                    startActivity(Intent(this, PlayActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .putExtra("core", core).putExtra("path", target.path).putExtra("sys", sys).putExtra("name", name).putExtra("id", "rom:${target.path}")
                        .putExtra("netHost", host).putExtra("netWifi", partyNet?.networkHandle ?: 0L).putExtra("netGetRom", true))
                } catch (e: Exception) { say("Couldn\u2019t open the game (${e.message})") }
            }
            .setNegativeButton("Keep casting") { _, _ -> inviting = false }
            .setCancelable(false).show()
    }

    override fun onDestroy() {
        try { fpsView.removeCallbacks(fpsTick); tv.removeCallbacks(barsTick) } catch (_: Exception) {}
        CrashLog.note(this, "Guest: screen closed (finishing=$isFinishing, rotating=$isChangingConfigurations)")
        alive = false
        send(byteArrayOf(Couch.T_BYE.toByte()))
        try { dec?.stop(); dec?.release() } catch (_: Exception) {}
        try { hid?.unregisterApp() } catch (_: Exception) {}
        try { sock?.close() } catch (_: Exception) {}
        netCb?.let { try { getSystemService(android.net.ConnectivityManager::class.java).unregisterNetworkCallback(it) } catch (_: Exception) {} }
        super.onDestroy()
    }

    // ---------- the on-screen controller ----------
    private inner class PadView(c: Context) : View(c) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var btns = listOf<Btn>()
        private var sx = 0f; private var sy = 0f; private var sr = 0f          // the left stick
        private val owner = HashMap<Int, Int>()                                  // finger -> button index, -1 stick, -2 crop, -3 bluetooth, -4 leave
        private var stickId = -1; private var stickX = 0f; private var stickY = 0f

        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            val u = minOf(h / 100f, w / 190f); sr = 15 * u; sx = 20 * u + sr; sy = h - 22 * u - sr / 2
            val fx = w - 26 * u; val fy = h - 30 * u; val d = 12 * u; val r = 8 * u
            btns = listOf(Btn("A", PadState.A, fx, fy + d, r), Btn("B", PadState.B, fx + d, fy, r), Btn("X", PadState.X, fx - d, fy, r), Btn("Y", PadState.Y, fx, fy - d, r),
                Btn("L1", PadState.L1, 14 * u, 10 * u, 7 * u), Btn("L2", PadState.L2, 14 * u, 24 * u, 7 * u),
                Btn("R1", PadState.R1, w - 14 * u, 10 * u, 7 * u), Btn("R2", PadState.R2, w - 14 * u, 24 * u, 7 * u),
                Btn("SEL", PadState.SELECT, w / 2 - 12 * u, h - 8 * u, 6 * u), Btn("START", PadState.START, w / 2 + 12 * u, h - 8 * u, 6 * u),
                Btn("VIEW", 0, w / 2 - 12 * u, 8 * u, 6 * u), Btn("BT", 0, w / 2f, 8 * u, 6 * u), Btn("EXIT", 0, w / 2 + 12 * u, 8 * u, 6 * u))
        }
        override fun onDraw(c: Canvas) {
            paint.style = Paint.Style.FILL; paint.color = 0x33FFFFFF; c.drawCircle(sx, sy, sr, paint)
            paint.color = 0x66FFFFFF; c.drawCircle(sx + stickX * sr * 0.6f, sy + stickY * sr * 0.6f, sr * 0.45f, paint)
            for ((i, b) in btns.withIndex()) {
                val on = owner.containsValue(i)
                paint.color = if (on) 0x99FFFFFF.toInt() else 0x44FFFFFF; paint.style = Paint.Style.FILL; c.drawCircle(b.cx, b.cy, b.r, paint)
                paint.color = 0xCCFFFFFF.toInt(); paint.textAlign = Paint.Align.CENTER; paint.textSize = b.r * if (b.label.length > 2) 0.62f else 0.9f
                c.drawText(b.label, b.cx, b.cy + paint.textSize * 0.35f, paint)
            }
        }
        override fun onTouchEvent(e: MotionEvent): Boolean {
            val act = e.actionMasked
            if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_POINTER_DOWN) {
                val i = e.actionIndex; val id = e.getPointerId(i); val x = e.getX(i); val y = e.getY(i)
                if (hypot(x - sx, y - sy) < sr * 1.6f && stickId < 0) { stickId = id; owner[id] = -1; moveStick(x, y) }
                else {
                    var best = -1; var bd = Float.MAX_VALUE
                    for ((k, b) in btns.withIndex()) { val d = hypot(x - b.cx, y - b.cy); if (d < b.r * 1.5f && d < bd) { bd = d; best = k } }
                    if (best >= 0) { owner[id] = best; press(best) }
                }
            } else if (act == MotionEvent.ACTION_MOVE) {
                for (i in 0 until e.pointerCount) if (owner[e.getPointerId(i)] == -1) moveStick(e.getX(i), e.getY(i))
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_POINTER_UP || act == MotionEvent.ACTION_CANCEL) {
                val i = e.actionIndex; val id = e.getPointerId(i)
                if (act == MotionEvent.ACTION_CANCEL) { owner.clear(); stickId = -1; stickX = 0f; stickY = 0f; touch.ax[0] = 0; touch.ax[1] = 0 }
                else { if (owner[id] == -1) { stickId = -1; stickX = 0f; stickY = 0f; touch.ax[0] = 0; touch.ax[1] = 0 }; owner.remove(id) }
            }
            var m = 0
            for (k in owner.values) if (k >= 0 && btns[k].bit != 0) m = m or btns[k].bit
            touch.btn = m
            invalidate(); return true
        }
        private fun moveStick(x: Float, y: Float) {
            var dx = (x - sx) / sr; var dy = (y - sy) / sr; val l = hypot(dx, dy); if (l > 1f) { dx /= l; dy /= l }
            stickX = dx; stickY = dy; touch.ax[0] = (dx * 127).toInt(); touch.ax[1] = (dy * 127).toInt()
        }
        private fun press(k: Int) { when (btns[k].label) { "VIEW" -> cycleCrop(); "BT" -> bluetoothPad(); "EXIT" -> finish() } }
    }
}
