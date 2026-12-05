package com.armplay

import com.swordfish.libretrodroid.LibretroDroid
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.zip.CRC32

/**
 * NetPlay: two phones on the party's Wi-Fi, both running the same game in ArmPlay's own emulator, kept identical frame for frame.
 * No video travels: only buttons (a few bytes a frame). The emulator side is in libretrodroid/src/main/cpp/netplay.h.
 *
 *  - Setting up, over TCP (the host listens on CTRL_PORT): the host sends the game's settings (emulator version and options), then its
 *    saved spot (state + in-game save memory). The guest loads it, says ready, the host says go, and both start counting frames from 0.
 *  - Playing, over UDP: each phone sends its own player's buttons for the next frames, repeating the last dozen in every packet so a
 *    lost packet costs nothing. A frame waits until both players' buttons for it are here.
 *  - Every 120 frames both phones fingerprint the game (small games): if they ever differ, the host sends its spot again (a resync).
 */
class NetPlay(private val ctx: android.content.Context, private val isHost: Boolean, private val cb: Callbacks, private val wifi: android.net.Network? = null) {
    // wifi: the party's Wi-Fi, for a guest that joined it from inside ArmPlay. That Wi-Fi has no internet, so the phone keeps using
    // mobile data for everything else, and a socket that isn't tied to the party Wi-Fi can't reach the host at all

    interface Callbacks {
        /** guest, before its emulator starts: the host's emulator version and options */
        fun netConfig(coreVer: String, opts: List<Pair<String, String>>)
        /** host: pause the game and hand over its saved spot and in-game save memory (any thread; may block until done) */
        fun netCaptureState(): Pair<ByteArray, ByteArray?>?
        /** guest: pause, load this spot (any thread; may block until done) */
        fun netLoadState(state: ByteArray, sram: ByteArray?): Boolean
        /** both: start (or restart) playing together, from frame 0 */
        fun netGo()
        /** the other phone left or the connection broke */
        fun netEnded(why: String)
        /** a short message for the screen */
        fun netSay(s: String)
        /** guest: the emulator file this game needs, if this phone doesn't have that version yet (null: it does) */
        fun netNeedCore(coreVer: String): String?
        /** guest: the emulator, sent by the host (the party's Wi-Fi has no internet to download it from) */
        fun netSaveCore(coreVer: String, bytes: ByteArray): Boolean
        /** host: this game's emulator file, to send to a guest that hasn't got it */
        fun netCoreBytes(): ByteArray?
        /** guest: where to save the game, if it has to come from the host (a Free to share game this phone hasn't got); null: not needed */
        fun netRomTarget(): File?
        /** host: the game file, ONLY if it's marked Free to share (null otherwise: nothing else is ever sent) */
        fun netRomFile(): File?
    }

    companion object {
        const val CTRL_PORT = 47991
        const val HOST_UDP = 47992
        const val GUEST_UDP = 47993
        const val SHARE_MAX = 1024L * 1024 * 1024          // Free to share games are sent up to 1 GB (bigger ones take too long on a phone's Wi-Fi to be worth it)
        const val DELAY = 2          // frames of input delay: time for the buttons to cross the Wi-Fi (33 ms at 60 fps)

        private const val M_HELLO = 1; private const val M_CONFIG = 2; private const val M_WANT = 3; private const val M_STATE = 4
        private const val M_READY = 5; private const val M_GO = 6; private const val M_RESYNC = 7; private const val M_BYE = 8
        private const val M_WANTCORE = 9; private const val M_CORE = 10; private const val M_WANTROM = 11; private const val M_ROM = 12

        /** the same game on both phones: its size and the CRC of its first 4 MB (fast even for a CD image) */
        fun fingerprint(f: File): Pair<Long, Long> {
            val crc = CRC32()
            try {
                f.inputStream().use { s ->
                    val buf = ByteArray(64 * 1024); var left = 4 * 1024 * 1024
                    while (left > 0) { val n = s.read(buf, 0, minOf(buf.size, left)); if (n <= 0) break; crc.update(buf, 0, n); left -= n }
                }
            } catch (_: Exception) { }
            return f.length() to crc.value
        }
    }

    @Volatile var connected = false; private set
    @Volatile var playing = false; private set
    @Volatile private var closed = false
    private var server: ServerSocket? = null
    private var tcp: Socket? = null
    private var out: DataOutputStream? = null
    private var udp: DatagramSocket? = null
    private var peer: InetAddress? = null
    @Volatile private var epoch = 0
    private val local get() = if (isHost) 0 else 1

    // ---------------- setting up ----------------

    /** host: wait (up to a minute) for the guest to dial in */
    fun listen(coreVer: String, opts: List<Pair<String, String>>) {
        Thread({
            try {
                val ss = ServerSocket(); ss.reuseAddress = true; ss.bind(InetSocketAddress(CTRL_PORT)); ss.soTimeout = 60_000; server = ss
                val s = ss.accept(); try { ss.close() } catch (_: Exception) { }
                attach(s)
                val inp = DataInputStream(s.getInputStream().buffered())
                if (inp.readByte().toInt() != M_HELLO) throw Exception("not ArmPlay")
                val who = inp.readUTF()
                cb.netSay("$who joined: getting their game ready…")
                send { o -> o.writeByte(M_CONFIG); o.writeUTF(coreVer); o.writeInt(opts.size); for ((k, v) in opts) { o.writeUTF(k); o.writeUTF(v) } }
                hostLoop(inp)
            } catch (e: SocketTimeoutException) { if (!closed) cb.netEnded("Nobody joined") }
            catch (e: Exception) {
                CrashLog.note(ctx, "NetPlay host: ${e.javaClass.simpleName}: ${e.message}")
                if (!closed) cb.netEnded(if (connected) "Lost the connection to your friend" else "Couldn’t Link up (${e.message})")
            }
            finally { close(false) }
        }, "netplay-host").start()
    }

    private fun hostLoop(inp: DataInputStream) {
        while (!closed) {
            when (inp.readByte().toInt()) {
                M_WANT, M_RESYNC -> sendState()
                M_WANTROM -> {          // a Free to share game the guest hasn't got (refused for anything else). Streamed from the file: any size
                    val f = cb.netRomFile()
                    send { o ->
                        o.writeByte(M_ROM); o.writeLong(f?.length() ?: -1L)
                        if (f != null) f.inputStream().use { s -> val buf = ByteArray(256 * 1024); while (true) { val n = s.read(buf); if (n <= 0) break; o.write(buf, 0, n) } }
                    }
                }
                M_WANTCORE -> {          // the guest hasn't got this emulator: send ours (a few MB, over the party Wi-Fi)
                    val b = cb.netCoreBytes()
                    send { o -> o.writeByte(M_CORE); o.writeInt(b?.size ?: -1); if (b != null) o.write(b) }
                }
                M_READY -> { epoch++; val e = epoch; send { o -> o.writeByte(M_GO); o.writeInt(e) }; startPlaying() }
                M_BYE -> { cb.netEnded("Your friend unlinked"); return }
            }
        }
    }

    /** host: send everyone the game as it is right now (after loading a save slot: everyone plays that save) */
    fun shareNow() { if (!isHost) return; Thread { try { sendState() } catch (_: Exception) { } }.start() }

    private fun sendState() {
        playing = false
        val (state, sram) = cb.netCaptureState() ?: throw Exception("couldn’t save the game")
        send { o -> o.writeByte(M_STATE); o.writeInt(state.size); o.write(state); o.writeInt(sram?.size ?: -1); if (sram != null) o.write(sram) }
    }

    /** guest: dial the host (before the emulator starts: the host's settings come first) */
    fun join(hostIp: String, myName: String) {
        Thread({
            try {
                val s = Socket(); wifi?.bindSocket(s); s.connect(InetSocketAddress(hostIp, CTRL_PORT), 8000)
                attach(s)
                send { o -> o.writeByte(M_HELLO); o.writeUTF(myName) }
                val inp = DataInputStream(s.getInputStream().buffered())
                if (inp.readByte().toInt() != M_CONFIG) throw Exception("unexpected answer")
                val ver = inp.readUTF(); val n = inp.readInt()
                val opts = (0 until n).map { inp.readUTF() to inp.readUTF() }
                // no emulator for this game yet (and the party's Wi-Fi has no internet): the host sends its own
                if (cb.netNeedCore(ver) != null) {
                    cb.netSay("Getting the emulator from the host\u2026")
                    send { o -> o.writeByte(M_WANTCORE) }
                    if (inp.readByte().toInt() != M_CORE) throw Exception("unexpected answer")
                    val len = inp.readInt(); if (len <= 0) throw Exception("the host couldn\u2019t send its emulator")
                    val core = ByteArray(len).also { inp.readFully(it) }
                    if (!cb.netSaveCore(ver, core)) throw Exception("couldn\u2019t save the emulator")
                }
                val target = cb.netRomTarget()
                if (target != null) {
                    cb.netSay("Getting the game from the host\u2026")
                    send { o -> o.writeByte(M_WANTROM) }
                    if (inp.readByte().toInt() != M_ROM) throw Exception("unexpected answer")
                    val len = inp.readLong(); if (len <= 0) throw Exception("the host can\u2019t share this game")
                    target.parentFile?.mkdirs()
                    val part = File(target.path + ".part")
                    // straight to the file (never all in memory), with how far it's got
                    part.outputStream().use { o ->
                        val buf = ByteArray(256 * 1024); var got = 0L; var shown = -1; val t0 = System.currentTimeMillis()
                        while (got < len) {
                            val n = inp.read(buf, 0, minOf(buf.size.toLong(), len - got).toInt()); if (n <= 0) throw Exception("the connection dropped")
                            o.write(buf, 0, n); got += n
                            val pc = (got * 100 / len).toInt()
                            if (pc != shown && (pc % 5 == 0 || got == len)) {
                                shown = pc
                                val secs = (System.currentTimeMillis() - t0) / 1000f; val mbps = if (secs > 0.5f) got * 8 / 1e6f / secs else 0f
                                cb.netSay("Getting the game from the host\u2026 $pc%" + if (mbps > 0) "  (${mbps.toInt()} Mbit/s)" else "")
                            }
                        }
                    }
                    if (!part.renameTo(target)) throw Exception("couldn\u2019t save the game")
                }
                cb.netConfig(ver, opts)
                guestLoop(inp)
            } catch (e: Exception) {
                CrashLog.note(ctx, "NetPlay guest: ${e.javaClass.simpleName}: ${e.message} (host $hostIp, party Wi-Fi ${if (wifi != null) "tied" else "not tied"})")
                if (!closed) cb.netEnded(if (connected) "Lost the connection to the host" else "Couldn’t reach the host (${e.message})")
            }
            finally { close(false) }
        }, "netplay-guest").start()
    }

    /** guest: the emulator is running (and paused): ask for the host's spot */
    fun ready() { Thread { try { send { o -> o.writeByte(M_WANT) } } catch (_: Exception) { } }.start() }

    private fun guestLoop(inp: DataInputStream) {
        while (!closed) {
            when (inp.readByte().toInt()) {
                M_STATE -> {
                    playing = false
                    val st = ByteArray(inp.readInt()).also { inp.readFully(it) }
                    val sl = inp.readInt(); val sram = if (sl >= 0) ByteArray(sl).also { inp.readFully(it) } else null
                    if (!cb.netLoadState(st, sram)) throw Exception("couldn’t load the host’s game")
                    send { o -> o.writeByte(M_READY) }
                }
                M_GO -> { epoch = inp.readInt(); startPlaying() }
                M_BYE -> { cb.netEnded("The host unlinked"); return }
            }
        }
    }

    private fun attach(s: Socket) {
        s.tcpNoDelay = true; tcp = s; peer = s.inetAddress
        out = DataOutputStream(s.getOutputStream().buffered())
        val u = DatagramSocket(null); u.reuseAddress = true; u.bind(InetSocketAddress(if (isHost) HOST_UDP else GUEST_UDP)); u.soTimeout = 2
        try { wifi?.bindSocket(u) } catch (_: Exception) { }
        udp = u; connected = true
        Thread({ pump() }, "netplay-pump").start()
    }

    @Synchronized private fun send(w: (DataOutputStream) -> Unit) { val o = out ?: throw Exception("not connected"); w(o); o.flush() }

    private fun startPlaying() {
        synchronized(history) { history.clear() }
        localChecks.clear(); remoteChecks.clear()
        cb.netGo()          // (the game restarts its frame count at 0 inside netGo)
        playing = true
    }

    // ---------------- playing: buttons both ways, every frame ----------------

    private val history = ArrayList<IntArray>()          // my last few frames' buttons: frame, buttons, 4 axes
    private val localChecks = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    private val remoteChecks = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    @Volatile var stalledFor = 0L; private set          // ms the game has been waiting for the other phone's buttons
    @Volatile var mismatches = 0; private set

    private fun pump() {
        val buf = ByteArray(1500); val pk = DatagramPacket(buf, buf.size)
        var lastSend = 0L; var lastFrame = -1; var frameAt = System.currentTimeMillis()
        while (!closed) {
            val u = udp ?: break; val to = peer ?: break
            val now = System.currentTimeMillis()
            if (playing) {
                // mine: everything new since last time, and the last dozen again (lost packets cost nothing)
                val o = try { LibretroDroid.netplayTakeOutgoing() } catch (_: Throwable) { IntArray(0) }
                var fresh = false
                synchronized(history) {
                    var i = 0
                    while (i + 5 < o.size) { history.add(o.copyOfRange(i, i + 6)); i += 6; fresh = true }
                    while (history.size > 12) history.removeAt(0)
                }
                if (fresh || now - lastSend > 15) {
                    val p = synchronized(history) {
                        val b = java.nio.ByteBuffer.allocate(4 + history.size * 14)
                        b.put('I'.code.toByte()); b.put(epoch.toByte()); b.put(local.toByte()); b.put(history.size.toByte())
                        for (h in history) { b.putInt(h[0]); b.putShort(h[1].toShort()); for (a in 2..5) b.putShort(h[a].toShort()) }
                        b.array()
                    }
                    try { u.send(DatagramPacket(p, p.size, to, if (isHost) GUEST_UDP else HOST_UDP)) } catch (_: Exception) { }
                    lastSend = now
                }
                // fingerprints: mine to the other phone, and compared with theirs
                val ch = try { LibretroDroid.netplayTakeChecks() } catch (_: Throwable) { IntArray(0) }
                var i = 0
                while (i + 1 < ch.size) {
                    localChecks[ch[i]] = ch[i + 1]
                    val b = java.nio.ByteBuffer.allocate(10); b.put('X'.code.toByte()); b.put(epoch.toByte()); b.putInt(ch[i]); b.putInt(ch[i + 1])
                    try { u.send(DatagramPacket(b.array(), 10, to, if (isHost) GUEST_UDP else HOST_UDP)) } catch (_: Exception) { }
                    compare(ch[i]); i += 2
                }
                // waiting for the other phone?
                val f = try { LibretroDroid.netplayFrame() } catch (_: Throwable) { lastFrame }
                if (f != lastFrame) { lastFrame = f; frameAt = now; stalledFor = 0 } else stalledFor = now - frameAt
            }
            // theirs
            try {
                pk.length = buf.size; u.receive(pk)
                val b = java.nio.ByteBuffer.wrap(buf, 0, pk.length)
                when (b.get().toInt().toChar()) {
                    'I' -> if (playing && b.get().toInt() == (epoch and 0xFF).toByte().toInt()) {
                        val player = b.get().toInt(); val n = b.get().toInt() and 0xFF
                        for (k in 0 until n) {
                            if (b.remaining() < 14) break
                            val fr = b.int; val bt = b.short.toInt() and 0xFFFF; val a0 = b.short.toInt(); val a1 = b.short.toInt(); val a2 = b.short.toInt(); val a3 = b.short.toInt()
                            if (player != local) try { LibretroDroid.netplayPushRemote(fr, player, bt, a0, a1, a2, a3) } catch (_: Throwable) { }
                        }
                    }
                    'X' -> if (playing && b.get().toInt() == (epoch and 0xFF).toByte().toInt()) { val fr = b.int; remoteChecks[fr] = b.int; compare(fr) }
                }
            } catch (_: SocketTimeoutException) { } catch (_: Exception) { if (closed) break }
        }
    }

    private fun compare(frame: Int) {
        val a = localChecks[frame] ?: return; val b = remoteChecks[frame] ?: return
        localChecks.remove(frame); remoteChecks.remove(frame)
        if (a == b || !playing) return
        mismatches++
        CrashLog.note(ctx, "NetPlay: the two games drifted apart at frame $frame: putting them back together")
        cb.netSay("Getting back in sync…")
        playing = false
        Thread {
            try { if (isHost) sendState() else send { o -> o.writeByte(M_RESYNC) } } catch (_: Exception) { }
        }.start()
    }

    // ---------------- ending ----------------

    /** sayBye: tell the other phone (leaving on purpose) */
    fun close(sayBye: Boolean) {
        if (closed) return
        if (sayBye) try { send { o -> o.writeByte(M_BYE) } } catch (_: Exception) { }
        closed = true; playing = false; connected = false
        try { LibretroDroid.netplayStop() } catch (_: Throwable) { }
        try { server?.close() } catch (_: Exception) { }
        try { tcp?.close() } catch (_: Exception) { }
        try { udp?.close() } catch (_: Exception) { }
    }
}
