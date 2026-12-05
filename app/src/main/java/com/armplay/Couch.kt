package com.armplay

import io.github.muntashirakon.adb.AdbStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Virtual Couch Co-Op, the shared pieces. A "party" is made once in ArmPlay (you plus up to 7 others) and lives in
 * [CouchService], so it stays alive while you open one game after another. The host's screen and sound are shared with
 * everyone, and each guest is a controller (Player 2..8) on the host.
 *
 * Packets (UDP port 8081, all numbers big-endian):
 *   guest -> host  HELLO  [1][8 ascii token][name]      PING [0x30]      KEYREQ [0x31]      BYE [0x3F]
 *                  INPUT  [0x20][seq u16][7 bytes pad state]
 *   host -> guest  WELCOME [2][slot][w u16][h u16][padsOk][players]
 *                  VIDEO   [0x10][frame u32][index u16][count u16][key] + H.264 bytes (Annex B)
 *                  AUDIO   [0x11][seq u16] + 960 bytes of 48 kHz stereo 16-bit PCM (5 ms)
 *                  BYE [0x3F]
 */
object Couch {
    const val UDP_PORT = 8081
    const val HTTP_PORT = 8080
    const val HTTPS_PORT = 8443
    const val MAX_GUESTS = 7                      // 8 players with the host
    const val T_HELLO = 1; const val T_WELCOME = 2; const val T_VIDEO = 0x10; const val T_AUDIO = 0x11
    /** recovery data: one extra packet per FEC_GROUP video packets, the XOR of them all, so a guest can rebuild any one that goes missing */
    const val T_FEC = 0x12; const val FEC_GROUP = 6
    const val T_INPUT = 0x20; const val T_PING = 0x30; const val T_STATS = 0x32; const val T_KEYREQ = 0x31; const val T_HSTATS = 0x33; const val T_BYE = 0x3F
    /** NetPlay: the host invites guests to run the same game themselves (T_NETINVITE), they answer whether they have it (T_NETREPLY) */
    const val T_NETINVITE = 0x40; const val T_NETREPLY = 0x41
    const val MTU_DATA = 1200
    const val VD_NAME = "ArmPlay party"            // the screen copy we make: ArmPlay must never treat it as a second monitor

    /** what the party is doing right now (the lobby screen reads this) */
    class Info {
        @Volatile var running = false
        @Volatile var status = "Not hosting"
        @Volatile var ssid: String? = null
        @Volatile var pass: String? = null
        @Volatile var ip: String? = null
        @Volatile var token = ""
        @Volatile var w = 0
        @Volatile var h = 0
        @Volatile var audio = ""
        @Volatile var kbps = 0
        @Volatile var frames = 0L                 // pictures sent so far (the lobby turns this into frames per second)
        val rx = ConcurrentHashMap<String, Int>()               // key -> pictures per second that guest is actually showing
        val guests = ConcurrentHashMap<String, String>()       // key -> "Player 2: name"
    }
    val info = Info()
    private var fpsAt = 0L; private var fpsFrames = 0L; private var fpsNow = 0
    /** pictures sent to guests per second (measured between calls; call as often as you like) */
    @Synchronized fun castFps(): Int {
        val now = android.os.SystemClock.uptimeMillis(); val f = info.frames
        if (!info.running || fpsAt == 0L || now - fpsAt > 6000) { fpsAt = now; fpsFrames = f; if (!info.running) fpsNow = 0 }
        else if (now - fpsAt >= 900) { fpsNow = ((f - fpsFrames) * 1000 / (now - fpsAt)).toInt(); fpsAt = now; fpsFrames = f }
        return fpsNow
    }
    @Volatile var lobbyOpen = false                // the lobby is on screen (NFC taps only work then)

    /** "TV mode": no picture is sent; every phone is just a controller and everyone watches the host's screen (a phone plugged into a TV) */
    var padsOnly: Boolean
        get() = Prefs.p.getBoolean("cchPadsOnly", false)
        set(v) { Prefs.p.edit().putBoolean("cchPadsOnly", v).apply() }
    var netMode: Int
        get() = Prefs.p.getInt("cchNet", 0)                    // 0 private hotspot, 1 current Wi-Fi or my own hotspot
        set(v) { Prefs.p.edit().putInt("cchNet", v).apply() }
    var quality: Int
        get() = Prefs.p.getInt("cchQ", 1)                      // 0 fast, 1 balanced, 2 sharp
        set(v) { Prefs.p.edit().putInt("cchQ", v).apply() }
    var shareScreen: Boolean
        get() = Prefs.p.getBoolean("cchShare", true)
        set(v) { Prefs.p.edit().putBoolean("cchShare", v).apply() }
    fun qualityName() = arrayOf("Fast (480p)", "Balanced (720p)", "Sharp (1080p)", "Ultra (1440p, strong Wi-Fi)")[quality.coerceIn(0, 3)]
    fun lines() = intArrayOf(480, 720, 1080, 1440)[quality.coerceIn(0, 3)]
    fun maxKbps() = intArrayOf(4000, 9000, 18000, 28000)[quality.coerceIn(0, 3)]
    /** everybody gets their own copy of the stream, so the more people there are the lower it goes (about 48 Mbps in total at most) */
    fun kbpsFor(guests: Int) = minOf(maxKbps(), 48000 / maxOf(1, guests)).coerceAtLeast(2000)

    fun joinUrl(): String = "http://${info.ip}:$HTTP_PORT/join?session=${info.token}"
    /** short code somebody can type instead of scanning: "192.168.49.1 AB12CD34" */
    fun typedCode(): String = "${info.ip} ${info.token}"
    /** turns what somebody typed or pasted (a link, or the short code) into the party link, or null */
    fun parseCode(t: String): String? {
        val x = t.trim()
        if (x.contains("session=") || x.startsWith("armplay://")) return x
        val m = Regex("^(?:https?://)?(\\d{1,3}(?:\\.\\d{1,3}){3})(?::\\d+)?[\\s#/:,-]+([A-Za-z0-9]{8})$").find(x) ?: return null
        return "http://${m.groupValues[1]}:$HTTP_PORT/join?session=${m.groupValues[2]}"
    }
    /** the message the Share button sends: Wi-Fi to join, then the link and the short code */
    fun inviteText(): String {
        val sb = StringBuilder("Join my ArmPlay party!\n")
        val s = info.ssid
        if (s != null) { sb.append("1) Join the Wi-Fi \"").append(s).append("\""); if (!info.pass.isNullOrEmpty()) sb.append(", password: ").append(info.pass); sb.append("\n2) Open: ") } else sb.append("Open: ")
        sb.append(joinUrl()).append("\nOr in ArmPlay: Settings > Party > Join a party > Type or paste the party code, and enter: ").append(typedCode())
        return sb.toString()
    }
    fun wifiQr(): String? {
        val s = info.ssid ?: return null
        fun esc(x: String) = x.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace(":", "\\:").replace("\"", "\\\"")
        val p = info.pass
        return if (p.isNullOrEmpty()) "WIFI:T:nopass;S:${esc(s)};;" else "WIFI:T:WPA;S:${esc(s)};P:${esc(p)};;"
    }

    /** this phone's address on the party network: its own hotspot first, then Wi-Fi */
    fun hostIp(): String? {
        var best: String? = null; var rank = 99
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                val n = ni.name.lowercase()
                val r = when {
                    n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("softap") -> 0
                    n.startsWith("wlan") -> 1
                    n.startsWith("rndis") || n.startsWith("eth") -> 2
                    else -> continue
                }
                for (a in ni.interfaceAddresses) {
                    val ip = a.address as? Inet4Address ?: continue
                    if (ip.isLinkLocalAddress || !ip.isSiteLocalAddress) continue
                    if (r < rank) { rank = r; best = ip.hostAddress }
                }
            }
        } catch (_: Exception) {}
        return best
    }
}

/** one controller's state, the same 7 bytes everywhere (UDP, the web page, the virtual gamepad report) */
class PadState(var btn: Int = 0, var hat: Int = 0, val ax: IntArray = IntArray(4)) {
    fun write(b: ByteArray, o: Int) {
        b[o] = btn.toByte(); b[o + 1] = (btn shr 8).toByte(); b[o + 2] = hat.toByte()
        for (i in 0 until 4) b[o + 3 + i] = ax[i].coerceIn(-127, 127).toByte()
    }
    fun read(b: ByteArray, o: Int) {
        btn = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0x7F) shl 8); hat = b[o + 2].toInt() and 15
        for (i in 0 until 4) ax[i] = b[o + 3 + i].toInt()
    }
    fun bytes() = ByteArray(7).also { write(it, 0) }
    fun same(o: PadState) = btn == o.btn && hat == o.hat && ax.contentEquals(o.ax)
    fun copyFrom(o: PadState) { btn = o.btn; hat = o.hat; for (i in 0 until 4) ax[i] = o.ax[i] }
    companion object {
        // button bits, in the order Android reads a generic gamepad: A B C X Y Z L1 R1 L2 R2 Select Start Mode L3 R3
        const val A = 1 shl 0; const val B = 1 shl 1; const val X = 1 shl 3; const val Y = 1 shl 4
        const val L1 = 1 shl 6; const val R1 = 1 shl 7; const val L2 = 1 shl 8; const val R2 = 1 shl 9
        const val SELECT = 1 shl 10; const val START = 1 shl 11; const val MODE = 1 shl 12; const val L3 = 1 shl 13; const val R3 = 1 shl 14
        /** HID hat: 0 none, 1 up, 2 up-right, 3 right, 4 down-right, 5 down, 6 down-left, 7 left, 8 up-left */
        fun hat(dx: Int, dy: Int): Int = when {
            dx == 0 && dy < 0 -> 1; dx > 0 && dy < 0 -> 2; dx > 0 && dy == 0 -> 3; dx > 0 && dy > 0 -> 4
            dx == 0 && dy > 0 -> 5; dx < 0 && dy > 0 -> 6; dx < 0 && dy == 0 -> 7; dx < 0 && dy < 0 -> 8; else -> 0
        }
        /** the gamepad's HID report descriptor: 15 buttons, a hat, two sticks (X Y Z Rz) */
        val DESC = intArrayOf(
            0x05, 0x01, 0x09, 0x05, 0xA1, 0x01,
            0x05, 0x09, 0x19, 0x01, 0x29, 0x0F, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x0F, 0x81, 0x02,
            0x75, 0x01, 0x95, 0x01, 0x81, 0x03,
            0x05, 0x01, 0x09, 0x39, 0x15, 0x01, 0x25, 0x08, 0x35, 0x00, 0x46, 0x3B, 0x01, 0x65, 0x14, 0x75, 0x04, 0x95, 0x01, 0x81, 0x42,
            0x75, 0x04, 0x95, 0x01, 0x81, 0x03,
            0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x32, 0x09, 0x35, 0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x04, 0x81, 0x02,
            0xC0)
    }
}

/**
 * Extra controllers for the host. Android's own `hid` shell command makes real virtual gamepads (each a separate
 * controller, so games see Player 2, 3, 4...), but only the shell may use it: ArmPlay's wireless-debugging helper is that shell.
 */
object CouchPads {
    private var st: AdbStream? = null
    private var out: OutputStream? = null
    private val reg = HashMap<Int, Long>()                   // slot -> when it may be used
    @Volatile var status = "Not started"

    @Synchronized private fun open(): Boolean {
        if (out != null) return true
        val s = Adb.stream("hid -") ?: run { status = "No link to the Wireless debugging helper (it is ${Adb.state}; needs Settings > Phone set up, and it may drop when the party\u2019s Wi-Fi starts)"; return false }
        st = s; out = s.openOutputStream(); status = "Ready"
        thread(name = "couch-hid") {
            try { s.openInputStream().bufferedReader().forEachLine { status = "hid said: $it" } } catch (_: Exception) {}
            synchronized(this) { if (st === s) { out = null; st = null; reg.clear(); status = "The controller helper stopped (${status})" } }
        }
        return true
    }
    fun available() = Adb.ready()
    /** opens the controller link early (before the party\u2019s own Wi-Fi comes up, which can cut the wireless-debugging link) */
    fun prime() { Thread { killStray(); open() }.start() }
    /** the shell\u2019s `hid` program keeps its virtual controllers alive after we let go of it, so it is stopped by name */
    /** nothing needs a virtual controller right now (no party, no helper mouse): clears any the shell left behind, so games stop seeing a phantom controller */
    fun clearIfIdle() { if (!Couch.info.running && !MouseHid.active) killStray() }
    fun killStray() { try { if (Adb.ready()) Adb.exec("pkill -f com.android.commands.hid.Hid", 3000) } catch (_: Exception) {} }

    @Synchronized fun register(slot: Int) {
        if (!open() || reg.containsKey(slot)) return
        reg[slot] = System.currentTimeMillis() + 500
        send("{\"id\":${slot + 1},\"command\":\"register\",\"name\":\"ArmPlay Player ${slot + 2}\",\"vid\":6353,\"pid\":${18900 + slot}," +
            "\"bus\":\"usb\",\"descriptor\":[${PadState.DESC.joinToString(",")}]}")
    }
    @Synchronized fun report(slot: Int, p: PadState) {
        val ready = reg[slot] ?: return
        if (System.currentTimeMillis() < ready) return
        val b = p.bytes()
        send("{\"id\":${slot + 1},\"command\":\"report\",\"report\":[${b.joinToString(",") { (it.toInt() and 0xFF).toString() }}]}")
    }
    @Synchronized fun close() {
        try { out?.close() } catch (_: Exception) {}
        try { st?.close() } catch (_: Exception) {}
        out = null; st = null; reg.clear()
        Thread { killStray() }.start()
    }
    private fun send(s: String) {
        try { out?.let { it.write((s + "\n").toByteArray()); it.flush() } }
        catch (e: Exception) { status = "Lost the controller link"; out = null; st = null; reg.clear() }
    }
}
